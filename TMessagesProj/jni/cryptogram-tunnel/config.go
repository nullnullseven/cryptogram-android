package main

import (
	"encoding/base64"
	"encoding/hex"
	"net/netip"
	"regexp"
	"strconv"
	"strings"
)

// A WireGuard or AmneziaWG .conf file, as every WireGuard app writes it.
// Commands inside it (PostUp and the like) are never run, DNS is not used: Telegram connects by address.
type config struct {
	awg    bool
	mtu    int
	addrs  []netip.Addr
	device string // in the words of the engine
	peers  []peer
}

type peer struct {
	key, lines, host string
	port             uint16
}

// What is wrong, for the screen: a word, and the name of the line if there is one. Never a value: it may be a key.
type confError struct{ what, line string }

func (e confError) Error() string { return e.what + "|" + e.line }

const maxConf = 64 << 10

var (
	ignored   = words("dns table preup postup predown postdown saveconfig fwmark listenport j1 j2 j3 itime")
	numbers   = map[string]uint64{"jc": 128, "jmin": 1280, "jmax": 1280, "s1": 1280, "s2": 1280, "s3": 1280, "s4": 1280}
	ranges    = map[string]string{"h1": "h1", "h2": "h2", "h3": "h3", "h4": "h4", "contentpaddingaddition": "content_padding_addition", "rekeyaftertime": "rekey_after_time", "rekeytimeout": "rekey_timeout", "rejectaftertime": "reject_after_time", "keepalivetimeout": "keepalive_timeout", "maxhandshakeattempts": "max_handshake_attempts"}
	switches  = map[string]string{"randomtrailers": "random_trailers", "disablecookies": "disable_cookies"}
	packets   = words("i1 i2 i3 i4 i5")
	rangeForm = regexp.MustCompile(`^[0-9]{1,10}(-[0-9]{1,10})?$`)
	chainForm = regexp.MustCompile(`^(\s*<(b 0x[0-9a-fA-F]+|[a-z]{1,2}( [0-9]{1,4})?)>)+\s*$`)
)

func words(list string) map[string]bool {
	m := map[string]bool{}
	for _, w := range strings.Fields(list) {
		m[w] = true
	}
	return m
}

func hexKey(value string) (string, bool) {
	raw, err := base64.StdEncoding.Strict().DecodeString(value)
	return hex.EncodeToString(raw), err == nil && len(raw) == 32
}

func parse(text string) (*config, error) {
	if len(text) > maxConf {
		return nil, confError{"format", ""}
	}
	c := &config{mtu: 1280}
	var device, lines strings.Builder
	var now *peer
	private, allowed := false, false
	section := ""
	finish := func() error {
		if now == nil {
			return nil
		}
		if now.key == "" {
			return confError{"missing", "PublicKey"}
		}
		if now.host == "" {
			return confError{"missing", "Endpoint"}
		}
		if !allowed {
			return confError{"missing", "AllowedIPs"}
		}
		now.lines = lines.String()
		c.peers = append(c.peers, *now)
		return nil
	}
	for _, line := range strings.Split(strings.TrimPrefix(text, "\ufeff"), "\n") {
		line, _, _ = strings.Cut(line, "#")
		line = strings.TrimSpace(line)
		if line == "" {
			continue
		}
		if line[0] == '[' {
			section = strings.ToLower(line)
			switch section {
			case "[interface]":
				if now != nil || private {
					return nil, confError{"format", ""}
				}
			case "[peer]":
				if err := finish(); err != nil {
					return nil, err
				}
				now, allowed = &peer{}, false
				lines.Reset()
			default:
				return nil, confError{"format", ""}
			}
			continue
		}
		name, value, ok := strings.Cut(line, "=")
		name, value = strings.TrimSpace(name), strings.TrimSpace(value)
		key := strings.ToLower(name)
		if !ok || section == "" || len(name) == 0 || len(name) > 32 || strings.ContainsFunc(name, func(r rune) bool { return (r|32) < 'a' && (r < '0' || r > '9') || (r|32) > 'z' }) {
			return nil, confError{"format", ""}
		}
		for i := 0; i < len(value); i++ {
			if value[i] < ' ' || value[i] > '~' {
				if section == "[interface]" && ignored[key] {
					break
				}
				return nil, confError{"value", name}
			}
		}
		bad := confError{"value", name}
		if section == "[interface]" {
			_, isRange := ranges[key]
			_, isNumber := numbers[key]
			_, isSwitch := switches[key]
			if isRange || isNumber || isSwitch || packets[key] || key == "headerprotectionkey" {
				if value == "" {
					continue // Amnezia writes the unused ones so
				}
				c.awg = true
			}
			switch {
			case key == "privatekey":
				k, ok := hexKey(value)
				if !ok || private {
					return nil, bad
				}
				private = true
				device.WriteString("private_key=" + k + "\n")
			case key == "address":
				for _, one := range strings.Split(value, ",") {
					one, _, _ = strings.Cut(strings.TrimSpace(one), "/")
					a, err := netip.ParseAddr(one)
					if err != nil || a.Zone() != "" || a.Is4In6() || len(c.addrs) >= 16 {
						return nil, bad
					}
					c.addrs = append(c.addrs, a)
				}
			case key == "mtu":
				n, err := strconv.Atoi(value)
				if err != nil || n != 0 && n < 576 || n > 9000 {
					return nil, bad
				}
				if n != 0 {
					c.mtu = min(max(n, 1280), 1500)
				}
			case isNumber:
				n, err := strconv.ParseUint(value, 10, 32)
				if err != nil || n > numbers[key] {
					return nil, bad
				}
				device.WriteString(key + "=" + strconv.FormatUint(n, 10) + "\n")
			case isRange:
				if !rangeForm.MatchString(value) {
					return nil, bad
				}
				device.WriteString(ranges[key] + "=" + value + "\n")
			case isSwitch:
				on, ok := map[string]string{"true": "true", "on": "true", "1": "true", "yes": "true", "false": "false", "off": "false", "0": "false", "no": "false"}[strings.ToLower(value)]
				if !ok {
					return nil, bad
				}
				device.WriteString(switches[key] + "=" + on + "\n")
			case packets[key]:
				if !chainForm.MatchString(value) {
					return nil, bad
				}
				device.WriteString(key + "=" + value + "\n")
			case key == "headerprotectionkey":
				k, ok := hexKey(value)
				if !ok {
					return nil, bad
				}
				device.WriteString("header_protection_key=" + k + "\n")
			case !ignored[key]:
				return nil, confError{"unknown", name}
			}
			continue
		}
		switch key {
		case "publickey":
			k, ok := hexKey(value)
			if !ok || now.key != "" {
				return nil, bad
			}
			now.key = k
		case "presharedkey":
			k, ok := hexKey(value)
			if !ok && value != "" {
				return nil, bad
			}
			if value != "" {
				lines.WriteString("preshared_key=" + k + "\n")
			}
		case "allowedips":
			for _, one := range strings.Split(value, ",") {
				one = strings.TrimSpace(one)
				if one == "" {
					continue
				}
				p, err := netip.ParsePrefix(one)
				if err != nil {
					a, err2 := netip.ParseAddr(one)
					if err2 != nil || a.Zone() != "" {
						return nil, bad
					}
					p = netip.PrefixFrom(a, a.BitLen())
				}
				if p.Addr().Is4In6() {
					return nil, bad
				}
				lines.WriteString("allowed_ip=" + p.Masked().String() + "\n")
				allowed = true
			}
		case "endpoint":
			host, port, ok := cutLast(value)
			n, err := strconv.ParseUint(port, 10, 16)
			if !ok || err != nil || n == 0 || host == "" || len(host) > 253 || strings.ContainsAny(host, " /@|<>") {
				return nil, bad
			}
			now.host, now.port = host, uint16(n)
		case "persistentkeepalive":
			if strings.EqualFold(value, "off") || value == "" {
				value = "0"
			}
			if !rangeForm.MatchString(value) {
				return nil, bad
			}
			lines.WriteString("persistent_keepalive_interval=" + value + "\n")
		default:
			return nil, confError{"unknown", name}
		}
	}
	if section == "" {
		return nil, confError{"format", ""}
	}
	if err := finish(); err != nil {
		return nil, err
	}
	if !private {
		return nil, confError{"missing", "PrivateKey"}
	}
	if len(c.addrs) == 0 {
		return nil, confError{"missing", "Address"}
	}
	if len(c.peers) == 0 {
		return nil, confError{"missing", "Peer"}
	}
	c.device = device.String()
	return c, nil
}

// host:port or [v6]:port
func cutLast(value string) (host, port string, ok bool) {
	i := strings.LastIndexByte(value, ':')
	if i < 0 {
		return "", "", false
	}
	host, port = value[:i], value[i+1:]
	if strings.HasPrefix(host, "[") && strings.HasSuffix(host, "]") {
		host = host[1 : len(host)-1]
	} else if strings.ContainsAny(host, ":[]") {
		return "", "", false
	}
	return host, port, true
}
