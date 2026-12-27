// The WireGuard / AmneziaWG tunnel of Cryptogram: a door for Telegram's own proxy setting (SOCKS5 on 127.0.0.1)
// with the tunnel behind it. No VPN permission, no system interface: only what enters the door goes into the tunnel,
// and what cannot go into the tunnel goes nowhere. Nothing is ever written to a log.
package main

import (
	"context"
	"crypto/subtle"
	"errors"
	"io"
	"net"
	"net/netip"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/amnezia-vpn/amneziawg-go/v3/conn"
	"github.com/amnezia-vpn/amneziawg-go/v3/device"
	"github.com/amnezia-vpn/amneziawg-go/v3/tun/netstack"
	"gvisor.dev/gvisor/pkg/log"
)

func init() {
	// the network stack has a log of its own, and some of its parts already hold the first one
	log.Log().Emitter = &log.Writer{Next: io.Discard}
	log.SetTarget(&log.Writer{Next: io.Discard})
}

const (
	helloTime = 10 * time.Second
	dialTime  = 15 * time.Second
	maxConns  = 512
)

type door struct {
	ln    net.Listener
	login []byte // what a client has to say: length, name, length, password

	op sync.Mutex // one change of the tunnel at a time

	mu     sync.Mutex
	conf   *config
	dev    *device.Device
	net    *netstack.Net
	ready  chan struct{} // closed while there is a tunnel
	conns  map[net.Conn]struct{}
	closed bool
}

func open(user, pass string) (*door, error) {
	if user == "" || pass == "" || len(user) > 255 || len(pass) > 255 {
		return nil, errors.New("login")
	}
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		return nil, err
	}
	login := append([]byte{byte(len(user))}, user...)
	login = append(append(login, byte(len(pass))), pass...)
	d := &door{ln: ln, login: login, ready: make(chan struct{}), conns: map[net.Conn]struct{}{}}
	go d.accept()
	return d, nil
}

func (d *door) port() int { return d.ln.Addr().(*net.TCPAddr).Port }

func (d *door) accept() {
	for {
		c, err := d.ln.Accept()
		if err != nil {
			if errors.Is(err, net.ErrClosed) {
				return
			}
			time.Sleep(100 * time.Millisecond) // out of descriptors: later there may be some
			continue
		}
		if !d.track(c) {
			c.Close()
			continue
		}
		go func() {
			defer d.drop(c)
			d.serve(c)
		}()
	}
}

func (d *door) track(c net.Conn) bool {
	d.mu.Lock()
	defer d.mu.Unlock()
	if d.closed || len(d.conns) >= maxConns {
		return false
	}
	d.conns[c] = struct{}{}
	return true
}

func (d *door) drop(c net.Conn) {
	c.Close()
	d.mu.Lock()
	delete(d.conns, c)
	d.mu.Unlock()
}

func (d *door) serve(c net.Conn) {
	c.SetDeadline(time.Now().Add(helloTime))
	if !d.greet(c) {
		return
	}
	to, code := target(c)
	if code != 0 {
		reply(c, code)
		return
	}
	c.SetDeadline(time.Now().Add(dialTime + 5*time.Second))
	ctx, cancel := context.WithTimeout(context.Background(), dialTime)
	far, err := d.dial(ctx, to)
	cancel()
	if err != nil {
		reply(c, 4)
		return
	}
	defer far.Close()
	if reply(c, 0) != nil {
		return
	}
	c.SetDeadline(time.Time{})
	done := make(chan struct{}, 2)
	pipe := func(a, b net.Conn) {
		io.Copy(a, b)
		done <- struct{}{}
	}
	go pipe(far, c)
	go pipe(c, far)
	<-done // Telegram never closes only a half
}

func (d *door) greet(c net.Conn) bool {
	var b [256]byte
	if _, err := io.ReadFull(c, b[:2]); err != nil || b[0] != 5 {
		return false
	}
	n := int(b[1])
	if _, err := io.ReadFull(c, b[:n]); err != nil {
		return false
	}
	if !strings.ContainsRune(string(b[:n]), 2) {
		c.Write([]byte{5, 0xff}) // without a password nobody comes in
		return false
	}
	if _, err := c.Write([]byte{5, 2}); err != nil {
		return false
	}
	said := make([]byte, 0, 512)
	if _, err := io.ReadFull(c, b[:1]); err != nil || b[0] != 1 {
		return false
	}
	for range 2 {
		if _, err := io.ReadFull(c, b[:1]); err != nil {
			return false
		}
		n, said = int(b[0]), append(said, b[0])
		if _, err := io.ReadFull(c, b[:n]); err != nil {
			return false
		}
		said = append(said, b[:n]...)
	}
	if subtle.ConstantTimeCompare(said, d.login) != 1 {
		c.Write([]byte{1, 1})
		return false
	}
	_, err := c.Write([]byte{1, 0})
	return err == nil
}

// Only connections and only by address: a name would have to be asked about somewhere.
func target(c net.Conn) (netip.AddrPort, byte) {
	var none netip.AddrPort
	var b [256]byte
	if _, err := io.ReadFull(c, b[:4]); err != nil || b[0] != 5 {
		return none, 1
	}
	if b[1] != 1 {
		return none, 7
	}
	var a netip.Addr
	switch b[3] {
	case 1:
		if _, err := io.ReadFull(c, b[:4]); err != nil {
			return none, 1
		}
		a = netip.AddrFrom4([4]byte(b[:4]))
	case 4:
		if _, err := io.ReadFull(c, b[:16]); err != nil {
			return none, 1
		}
		a = netip.AddrFrom16([16]byte(b[:16])).Unmap()
	default:
		return none, 8
	}
	if _, err := io.ReadFull(c, b[:2]); err != nil {
		return none, 1
	}
	return netip.AddrPortFrom(a, uint16(b[0])<<8|uint16(b[1])), 0
}

func reply(c net.Conn, code byte) error {
	_, err := c.Write([]byte{5, code, 0, 1, 0, 0, 0, 0, 0, 0})
	return err
}

// Through the tunnel or not at all.
func (d *door) dial(ctx context.Context, to netip.AddrPort) (net.Conn, error) {
	d.mu.Lock()
	ready := d.ready
	d.mu.Unlock()
	select {
	case <-ready:
	case <-ctx.Done():
		return nil, ctx.Err()
	}
	d.mu.Lock()
	n := d.net
	d.mu.Unlock()
	if n == nil {
		return nil, net.ErrClosed
	}
	c, err := n.DialContextTCPAddrPort(ctx, to)
	if err != nil {
		return nil, err // not c: a nil pointer inside an interface is not nil
	}
	return c, nil
}

func build(c *config, ends []string) (*device.Device, *netstack.Net, error) {
	t, n, err := netstack.CreateNetTUN(c.addrs, nil, c.mtu)
	if err != nil {
		return nil, nil, confError{"value", "Address"}
	}
	dev := device.NewDevice(t, conn.NewDefaultBind(), device.NewLogger(device.LogLevelSilent, ""))
	var s strings.Builder
	s.WriteString(c.device)
	for i, p := range c.peers {
		s.WriteString("public_key=" + p.key + "\nendpoint=" + ends[i] + "\n" + p.lines)
	}
	if dev.IpcSet(s.String()) != nil {
		dev.Close()
		return nil, nil, confError{"refused", ""} // its words could contain a key
	}
	return dev, n, nil
}

// The one name that is asked about outside: the server of the tunnel itself.
func (c *config) resolve(ctx context.Context) ([]string, error) {
	ends := make([]string, len(c.peers))
	for i, p := range c.peers {
		a, err := netip.ParseAddr(p.host)
		if err != nil {
			all, err := net.DefaultResolver.LookupNetIP(ctx, "ip", p.host)
			if err != nil || len(all) == 0 {
				return nil, confError{"server", ""}
			}
			a = all[0]
			for _, one := range all { // the old internet first: it is there almost everywhere
				if one.Unmap().Is4() {
					a = one
					break
				}
			}
		}
		ends[i] = netip.AddrPortFrom(a.Unmap(), p.port).String()
	}
	return ends, nil
}

// Puts up the tunnel, or another one instead of it.
func (d *door) up(text string) error {
	c, err := parse(text)
	if err != nil {
		return err
	}
	d.op.Lock()
	defer d.op.Unlock()
	d.leave()
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	ends, err := c.resolve(ctx)
	if err != nil {
		return err
	}
	dev, n, err := build(c, ends)
	if err != nil {
		return err
	}
	if dev.Up() != nil {
		dev.Close()
		return confError{"server", ""}
	}
	d.mu.Lock()
	if d.closed {
		d.mu.Unlock()
		dev.Close()
		return net.ErrClosed
	}
	d.conf, d.dev, d.net = c, dev, n
	close(d.ready)
	d.mu.Unlock()
	return nil
}

// Another network: a new socket, the address of the server is asked again.
func (d *door) refresh() error {
	d.op.Lock()
	defer d.op.Unlock()
	d.mu.Lock()
	c, dev := d.conf, d.dev
	d.mu.Unlock()
	if dev == nil {
		return confError{"server", ""}
	}
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	ends, err := c.resolve(ctx)
	if err == nil {
		var s strings.Builder
		for i, p := range c.peers {
			s.WriteString("public_key=" + p.key + "\nupdate_only=true\nendpoint=" + ends[i] + "\n")
		}
		if dev.IpcSet(s.String()) != nil {
			err = confError{"refused", ""}
		}
	}
	if dev.BindUpdate() != nil && err == nil {
		err = confError{"server", ""}
	}
	dev.SendKeepalivesToPeersWithCurrentKeypair()
	return err
}

// Under op: the tunnel goes away with everything that went through it.
func (d *door) leave() {
	d.mu.Lock()
	dev := d.dev
	if d.dev != nil {
		d.ready = make(chan struct{})
	}
	d.dev, d.net, d.conf = nil, nil, nil
	all := make([]net.Conn, 0, len(d.conns))
	for c := range d.conns {
		all = append(all, c)
	}
	d.mu.Unlock()
	if dev == nil {
		return
	}
	for _, c := range all {
		c.Close()
	}
	dev.Close()
}

func (d *door) shut() {
	d.mu.Lock()
	d.closed = true
	all := make([]net.Conn, 0, len(d.conns))
	for c := range d.conns {
		all = append(all, c)
	}
	d.mu.Unlock()
	d.ln.Close()
	for _, c := range all {
		c.Close()
	}
	d.op.Lock()
	defer d.op.Unlock()
	d.leave()
}

// Seconds since the server last shook hands, -1: never.
func (d *door) age() int64 {
	d.mu.Lock()
	dev := d.dev
	d.mu.Unlock()
	if dev == nil {
		return -1
	}
	all, err := dev.IpcGet()
	if err != nil {
		return -1
	}
	last := int64(0)
	for _, line := range strings.Split(all, "\n") {
		if v, ok := strings.CutPrefix(line, "last_handshake_time_sec="); ok {
			n, _ := strconv.ParseInt(v, 10, 64)
			last = max(last, n)
		}
	}
	if last == 0 {
		return -1
	}
	return max(time.Now().Unix()-last, 0)
}

// "ok|awg or wg|4 or 6|server:port" or what is wrong. The engine itself tries the settings, without any network.
func check(text string) string {
	c, err := parse(text)
	if err != nil {
		return err.Error()
	}
	ends := make([]string, len(c.peers))
	for i := range ends {
		ends[i] = "192.0.2.1:9"
	}
	dev, _, err := build(c, ends)
	if err != nil {
		return err.Error()
	}
	dev.Close()
	kind, family := "wg", "6"
	if c.awg {
		kind = "awg"
	}
	for _, a := range c.addrs {
		if a.Is4() {
			family = "4"
		}
	}
	return "ok|" + kind + "|" + family + "|" + net.JoinHostPort(c.peers[0].host, strconv.Itoa(int(c.peers[0].port)))
}
