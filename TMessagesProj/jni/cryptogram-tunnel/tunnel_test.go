package main

import (
	"bytes"
	"context"
	"crypto/ecdh"
	"crypto/rand"
	"encoding/base64"
	"encoding/hex"
	"fmt"
	"io"
	"net"
	"net/netip"
	"os"
	"strings"
	"testing"
	"time"

	"github.com/amnezia-vpn/amneziawg-go/v3/conn"
	"github.com/amnezia-vpn/amneziawg-go/v3/device"
	"github.com/amnezia-vpn/amneziawg-go/v3/tun/netstack"
)

type pair struct{ raw, pub []byte }

func key() pair {
	k, _ := ecdh.X25519().GenerateKey(rand.Reader)
	return pair{k.Bytes(), k.PublicKey().Bytes()}
}

func b64(b []byte) string { return base64.StdEncoding.EncodeToString(b) }

func freePort(t testing.TB) int {
	c, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	return c.LocalAddr().(*net.UDPAddr).Port
}

// A server at the other end: whoever connects to 10.9.0.1:443 or [fd00::1]:443 gets the same bytes back.
func server(t testing.TB, client pair, psk []byte, awg string) (pub []byte, port int, dev *device.Device) {
	k := key()
	port = freePort(t)
	tn, n, err := netstack.CreateNetTUN([]netip.Addr{netip.MustParseAddr("10.9.0.1"), netip.MustParseAddr("fd00::1")}, nil, 1280)
	if err != nil {
		t.Fatal(err)
	}
	dev = device.NewDevice(tn, conn.NewDefaultBind(), device.NewLogger(device.LogLevelSilent, ""))
	s := fmt.Sprintf("private_key=%x\nlisten_port=%d\n%spublic_key=%x\n", k.raw, port, awg, client.pub)
	if psk != nil {
		s += "preshared_key=" + hex.EncodeToString(psk) + "\n"
	}
	if err := dev.IpcSet(s + "allowed_ip=10.9.0.2/32\nallowed_ip=fd00::2/128\n"); err != nil {
		t.Fatal(err)
	}
	if err := dev.Up(); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(dev.Close)
	for _, a := range []string{"10.9.0.1:443", "[fd00::1]:443"} {
		l, err := n.ListenTCPAddrPort(netip.MustParseAddrPort(a))
		if err != nil {
			t.Fatal(err)
		}
		go func() {
			for {
				c, err := l.Accept()
				if err != nil {
					return
				}
				go func() { io.Copy(c, c); c.Close() }()
			}
		}()
	}
	return k.pub, port, dev
}

func text(client pair, pub, psk []byte, port int, extra string) string {
	s := "[Interface]\nPrivateKey = " + b64(client.raw) + "\nAddress = 10.9.0.2/32, fd00::2/128\nDNS = 1.1.1.1\n" + extra +
		"\n[Peer]\nPublicKey = " + b64(pub) + "\nAllowedIPs = 0.0.0.0/0, ::/0\nEndpoint = 127.0.0.1:" + fmt.Sprint(port) + "\nPersistentKeepalive = 25\n"
	if psk != nil {
		s += "PresharedKey = " + b64(psk) + "\n"
	}
	return s
}

func door1(t testing.TB) *door {
	d, err := open("name", "secret")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(d.shut)
	return d
}

func ask(t testing.TB, d *door, user, pass, to string) (net.Conn, byte) {
	c, err := net.Dial("tcp", d.ln.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { c.Close() })
	c.SetDeadline(time.Now().Add(30 * time.Second))
	b := make([]byte, 10)
	c.Write([]byte{5, 2, 0, 2})
	if _, err := io.ReadFull(c, b[:2]); err != nil || b[1] != 2 {
		t.Fatal("method", b[:2], err)
	}
	c.Write([]byte("\x01" + string(rune(len(user))) + user + string(rune(len(pass))) + pass))
	if _, err := io.ReadFull(c, b[:2]); err != nil {
		t.Fatal(err)
	}
	if b[1] != 0 {
		return c, 255
	}
	a := netip.MustParseAddrPort(to)
	r := []byte{5, 1, 0, 1}
	if a.Addr().Is6() {
		r[3] = 4
	}
	c.Write(append(append(r, a.Addr().AsSlice()...), byte(a.Port()>>8), byte(a.Port())))
	if _, err := io.ReadFull(c, b); err != nil {
		t.Fatal(err)
	}
	return c, b[1]
}

func echo(t testing.TB, c net.Conn, size int) {
	t.Helper()
	data := make([]byte, size)
	rand.Read(data)
	go c.Write(data)
	got := make([]byte, size)
	if _, err := io.ReadFull(c, got); err != nil || !bytes.Equal(got, data) {
		t.Fatal("echo", err)
	}
}

var kinds = []struct{ name, conf, server string }{
	{"wg", "", ""},
	{"wg with junk only on our side", "Jc = 4\nJmin = 40\nJmax = 70\nS1 = 0\nS2 = 0\nH1 = 1\nH2 = 2\nH3 = 3\nH4 = 4\nI1 = <b 0xc7000000010844><r 40><t>\nI2 = \n", ""},
	{"awg 1", "Jc = 4\nJmin = 40\nJmax = 70\nS1 = 86\nS2 = 57\nH1 = 1158\nH2 = 23434\nH3 = 99000\nH4 = 420000000\n",
		"s1=86\ns2=57\nh1=1158\nh2=23434\nh3=99000\nh4=420000000\n"},
	{"awg 2", "Jc = 4\nJmin = 10\nJmax = 50\nS1 = 86\nS2 = 57\nS3 = 20\nS4 = 12\nH1 = 100-200\nH2 = 300-400\nH3 = 500-600\nH4 = 700-1700\nI1 = <b 0x01><rc 5><rd 6>\n",
		"s1=86\ns2=57\ns3=20\ns4=12\nh1=100-200\nh2=300-400\nh3=500-600\nh4=700-1700\n"},
	{"awg 3.1", "S1 = 16\nS2 = 16\nS3 = 16\nS4 = 16\nH1 = 100-200\nH2 = 300-400\nH3 = 500-600\nH4 = 700-1700\nHeaderProtectionKey = " + b64(bytes.Repeat([]byte{7}, 32)) + "\nContentPaddingAddition = 1-30\nRandomTrailers = true\nDisableCookies = on\nRekeyAfterTime = 100-120\n",
		"s1=16\ns2=16\ns3=16\ns4=16\nh1=100-200\nh2=300-400\nh3=500-600\nh4=700-1700\nheader_protection_key=" + strings.Repeat("07", 32) + "\nrandom_trailers=true\n"},
}

func TestThrough(t *testing.T) {
	for _, k := range kinds {
		t.Run(k.name, func(t *testing.T) {
			t.Parallel()
			me, psk := key(), key().raw
			pub, port, _ := server(t, me, psk, k.server)
			d := door1(t)
			conf := text(me, pub, psk, port, k.conf)
			if r := check(conf); !strings.HasPrefix(r, "ok|") || strings.HasPrefix(r, "ok|awg") != (k.conf != "") {
				t.Fatal(r)
			}
			if d.age() != -1 {
				t.Fatal("age")
			}
			if err := d.up(conf); err != nil {
				t.Fatal(err)
			}
			for _, to := range []string{"10.9.0.1:443", "[fd00::1]:443"} {
				c, code := ask(t, d, "name", "secret", to)
				if code != 0 {
					t.Fatal(to, code)
				}
				echo(t, c, 3<<20)
				if err := d.refresh(); err != nil { // the network has changed: the same connection lives on
					t.Fatal(err)
				}
				echo(t, c, 1<<20)
			}
			if a := d.age(); a < 0 || a > 20 {
				t.Fatal("age", a)
			}
		})
	}
}

// The heart of it: a trap waits in the ordinary network at the very address Telegram asks for.
func TestNothingGoesPast(t *testing.T) {
	trap, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer trap.Close()
	hit := make(chan struct{}, 9)
	go func() {
		for {
			if _, err := trap.Accept(); err != nil {
				return
			}
			hit <- struct{}{}
		}
	}()
	to := trap.Addr().String()
	d := door1(t)
	if _, code := ask(t, d, "name", "secret", to); code == 0 { // no tunnel yet
		t.Fatal("before the tunnel")
	}
	me := key()
	pub, port, srv := server(t, me, nil, "")
	if err := d.up(text(me, pub, nil, port, "")); err != nil {
		t.Fatal(err)
	}
	if _, code := ask(t, d, "name", "secret", to); code == 0 {
		t.Fatal("with the tunnel")
	}
	c, code := ask(t, d, "name", "secret", "10.9.0.1:443")
	if code != 0 {
		t.Fatal(code)
	}
	echo(t, c, 1000)
	srv.Close() // the server has died
	if _, code := ask(t, d, "name", "secret", to); code == 0 {
		t.Fatal("after the server")
	}
	d.up("[Interface]\n") // a broken config changes nothing
	if _, code := ask(t, d, "name", "secret", to); code == 0 {
		t.Fatal("broken")
	}
	select {
	case <-hit:
		t.Fatal("LEAK")
	default:
	}
}

func TestStrangers(t *testing.T) {
	d := door1(t)
	if _, code := ask(t, d, "name", "Secret", "1.1.1.1:443"); code != 255 {
		t.Fatal("wrong password")
	}
	if _, code := ask(t, d, "names", "ecret", "1.1.1.1:443"); code != 255 {
		t.Fatal("moved border")
	}
	if a := d.ln.Addr().(*net.TCPAddr); !a.IP.Equal(net.IPv4(127, 0, 0, 1)) {
		t.Fatal("seen from outside", a)
	}
	for _, say := range []string{"\x05\x01\x00", "\x05\x00", "\x04\x01\x00", "GET / HTTP/1.1\r\n\r\n", "\x05\x01\x02\x01\x00\x00\x05\x01\x00\x01\x01\x01\x01\x01\x00\x50"} {
		c, _ := net.Dial("tcp", d.ln.Addr().String())
		c.SetDeadline(time.Now().Add(15 * time.Second))
		c.Write([]byte(say))
		got, _ := io.ReadAll(c)
		if len(got) > 0 && bytes.HasSuffix(got, []byte{5, 0}) || len(got) > 4 {
			t.Fatalf("%q: %v", say, got)
		}
	}
	// a name is not asked about, a UDP door and an incoming one are not opened
	for say, code := range map[string]byte{"\x05\x01\x00\x03\x0bexample.com\x00\x50": 8, "\x05\x03\x00\x01\x01\x01\x01\x01\x00\x50": 7, "\x05\x02\x00\x01\x01\x01\x01\x01\x00\x50": 7} {
		c, _ := net.Dial("tcp", d.ln.Addr().String())
		c.SetDeadline(time.Now().Add(15 * time.Second))
		c.Write([]byte("\x05\x01\x02\x01\x04name\x06secret" + say))
		got := make([]byte, 6)
		if _, err := io.ReadFull(c, got); err != nil || got[5] != code {
			t.Fatal(got, err, code)
		}
	}
	for _, l := range [][2]string{{"", "x"}, {"x", ""}} {
		if _, err := open(l[0], l[1]); err == nil {
			t.Fatal("open door without a password")
		}
	}
}

func TestSwapAndShut(t *testing.T) {
	me := key()
	pub1, port1, _ := server(t, me, nil, "")
	pub2, port2, _ := server(t, me, nil, "")
	d := door1(t)
	d.up(text(me, pub1, nil, port1, ""))
	c, code := ask(t, d, "name", "secret", "10.9.0.1:443")
	if code != 0 {
		t.Fatal(code)
	}
	echo(t, c, 1000)
	if err := d.up(text(me, pub2, nil, port2, "")); err != nil {
		t.Fatal(err)
	}
	if _, err := c.Read(make([]byte, 1)); err == nil {
		t.Fatal("the old connection is alive")
	}
	c, code = ask(t, d, "name", "secret", "10.9.0.1:443")
	if code != 0 {
		t.Fatal(code)
	}
	echo(t, c, 1000)
	d.shut()
	if _, err := net.DialTimeout("tcp", d.ln.Addr().String(), time.Second); err == nil {
		t.Fatal("still open")
	}
	if len(d.conns) != 0 && func() bool {
		time.Sleep(300 * time.Millisecond)
		d.mu.Lock()
		defer d.mu.Unlock()
		return len(d.conns) != 0
	}() {
		t.Fatal("connections left", len(d.conns))
	}
	if d.up(text(me, pub1, nil, port1, "")) == nil {
		t.Fatal("up after shut")
	}
	d.shut()
}

func TestWrongKey(t *testing.T) {
	me := key()
	_, port, _ := server(t, me, nil, "")
	d := door1(t)
	d.up(text(me, key().pub, nil, port, "")) // someone else at the server's address
	ctx, cancel := context.WithTimeout(context.Background(), 7*time.Second)
	defer cancel()
	if c, err := d.dial(ctx, netip.MustParseAddrPort("10.9.0.1:443")); err == nil || c != nil {
		t.Fatal("connected to an impostor")
	}
	if d.age() != -1 {
		t.Fatal("age")
	}
}

func TestParse(t *testing.T) {
	me, pub := key(), key().pub
	good := text(me, pub, nil, 51820, "")
	for name, s := range map[string]string{
		"windows": strings.ReplaceAll(good, "\n", "\r\n"), "bom": "\ufeff" + good, "comments": "# я\n" + strings.ReplaceAll(good, "\nDNS", " # адрес\nDNS"),
		"case": strings.Replace(strings.Replace(good, "PrivateKey", "privatekey", 1), "[Peer]", "[peer]", 1), "tight": strings.ReplaceAll(good, " = ", "="),
		"name": strings.Replace(good, "127.0.0.1", "engage.cloudflareclient.com", 1), "v6": strings.Replace(good, "127.0.0.1", "[2606:4700::1]", 1),
		"commands": strings.Replace(good, "DNS", "PostUp = iptables -A ё; rm -rf /\nTable = off\nDNS", 1),
		"old awg":  strings.Replace(good, "DNS", "J1 = <b 0x01>\nItime = 60\nJc = 3\nJmin = 1\nJmax = 2\nDNS", 1),
		"zero mtu": strings.Replace(good, "DNS", "MTU = 0\nDNS", 1),
	} {
		if r := check(s); !strings.HasPrefix(r, "ok|") {
			t.Error(name, r)
		}
	}
	secret := b64(me.raw)
	for want, s := range map[string]string{
		"format|": "vpn://abc", "format| ": "", "format|  ": "[Interface]\nhello", "format|   ": strings.Repeat("a", maxConf+1), "format|    ": "x = y\n" + good, "format|     ": good + good,
		"missing|PrivateKey": strings.Replace(good, "PrivateKey", "#", 1), "missing|Address": strings.Replace(good, "Address", "#", 1), "missing|Peer": good[:strings.Index(good, "[Peer]")],
		"missing|PublicKey": strings.Replace(good, "PublicKey", "#", 1), "missing|Endpoint": strings.Replace(good, "Endpoint", "#", 1), "missing|AllowedIPs": strings.Replace(good, "AllowedIPs", "#", 1),
		"value|PrivateKey": strings.Replace(good, secret, secret[:40], 1), "value|Endpoint": strings.Replace(good, ":51820", "", 1), "value|Endpoint ": strings.Replace(good, "51820", "70000", 1),
		"value|Endpoint  ": strings.Replace(good, "127.0.0.1", "a b", 1), "value|Address": strings.Replace(good, "10.9.0.2/32", "home", 1), "value|AllowedIPs": strings.Replace(good, "::/0", "all", 1),
		"value|Jc": strings.Replace(good, "DNS", "Jc = 4000000000\nDNS", 1), "value|S1": strings.Replace(good, "DNS", "S1 = -1\nDNS", 1), "value|H1": strings.Replace(good, "DNS", "H1 = 1\x00private_key=0\nDNS", 1),
		"value|I1": strings.Replace(good, "DNS", "I1 = <r 100000000>\nDNS", 1), "value|I1 ": strings.Replace(good, "DNS", "I1 = hello\nDNS", 1), "unknown|Jitter": strings.Replace(good, "DNS", "Jitter = 1\nDNS", 1),
		"refused|": strings.Replace(good, "DNS", "I1 = <b 0x123>\nDNS", 1),
	} {
		r := check(s)
		if r != strings.TrimRight(want, " ") {
			t.Errorf("want %q got %q", want, r)
		}
		if strings.Contains(r, secret[:12]) {
			t.Error("the key is in the answer")
		}
	}
	if c, _ := parse(strings.Replace(good, "DNS", "MTU = 1420\nDNS", 1)); c.mtu != 1420 {
		t.Error("mtu")
	}
}

func FuzzParse(f *testing.F) {
	me := key()
	for _, k := range kinds {
		f.Add(text(me, me.pub, me.raw, 1, k.conf))
	}
	f.Fuzz(func(t *testing.T, s string) {
		if c, err := parse(s); err == nil {
			// every line for the engine is one of its own words, nothing can be slipped in
			all := c.device
			for _, p := range c.peers {
				all += p.lines
			}
			for _, l := range strings.Split(strings.TrimSuffix(all, "\n"), "\n") {
				k, _, ok := strings.Cut(l, "=")
				if !ok || strings.Trim(k, "abcdefghijklmnopqrstuvwxyz_12345") != "" || k == "public_key" || k == "listen_port" || k == "fwmark" {
					t.Fatalf("%q", l)
				}
			}
			check(s)
		} else if len(err.Error()) > 50 {
			t.Fatal(err)
		}
	})
}

func FuzzDoor(f *testing.F) {
	d := door1(f)
	f.Add([]byte("\x05\x01\x02\x01\x04name\x06secret\x05\x01\x00\x03\x0bexample.com\x00\x50"))
	f.Fuzz(func(t *testing.T, b []byte) {
		a, z := net.Pipe()
		go func() { a.Write(b); a.Close() }()
		go io.Copy(io.Discard, a)
		if d.greet(z) {
			target(z)
		}
		z.Close()
	})
}

func TestMain(m *testing.M) { os.Exit(m.Run()) }
