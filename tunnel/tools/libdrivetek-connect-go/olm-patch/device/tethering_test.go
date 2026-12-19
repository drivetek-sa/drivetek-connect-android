package device

import (
	"encoding/binary"
	"io"
	"net/netip"
	"os"
	"sync"
	"testing"

	"golang.zx2c4.com/wireguard/tun"
)

func buildIPv4(proto byte, src, dst [4]byte, l4 []byte) []byte {
	pkt := make([]byte, 20+len(l4))
	pkt[0] = 0x45
	binary.BigEndian.PutUint16(pkt[2:4], uint16(len(pkt)))
	pkt[8] = 64
	pkt[9] = proto
	copy(pkt[12:16], src[:])
	copy(pkt[16:20], dst[:])
	// IPv4 header checksum
	var sum uint32
	for i := 0; i < 20; i += 2 {
		sum += uint32(binary.BigEndian.Uint16(pkt[i : i+2]))
	}
	for sum>>16 != 0 {
		sum = (sum & 0xffff) + (sum >> 16)
	}
	binary.BigEndian.PutUint16(pkt[10:12], ^uint16(sum))
	copy(pkt[20:], l4)
	return pkt
}

func l4TCPUDP(proto byte, srcPort, dstPort uint16, payload []byte, src, dst [4]byte) []byte {
	hdrLen := 8
	if proto == 6 {
		hdrLen = 20
	}
	b := make([]byte, hdrLen+len(payload))
	binary.BigEndian.PutUint16(b[0:2], srcPort)
	binary.BigEndian.PutUint16(b[2:4], dstPort)
	if proto == 6 {
		b[12] = 5 << 4
	}
	copy(b[hdrLen:], payload)
	// pseudo header checksum
	var sum uint32
	sum += uint32(binary.BigEndian.Uint16(src[0:2]))
	sum += uint32(binary.BigEndian.Uint16(src[2:4]))
	sum += uint32(binary.BigEndian.Uint16(dst[0:2]))
	sum += uint32(binary.BigEndian.Uint16(dst[2:4]))
	sum += uint32(proto)
	sum += uint32(len(b))
	off := 0
	if proto == 6 {
		off = 16
	} else {
		off = 6
	}
	for i := 0; i+1 < len(b); i += 2 {
		if i == off {
			continue
		}
		sum += uint32(binary.BigEndian.Uint16(b[i : i+2]))
	}
	if len(b)%2 == 1 {
		sum += uint32(b[len(b)-1]) << 8
	}
	for sum>>16 != 0 {
		sum = (sum & 0xffff) + (sum >> 16)
	}
	if proto == 6 {
		binary.BigEndian.PutUint16(b[16:18], ^uint16(sum))
	} else {
		c := ^uint16(sum)
		if c == 0 {
			c = 0xffff
		}
		binary.BigEndian.PutUint16(b[6:8], c)
	}
	return b
}

func verifyIPv4Checksum(t *testing.T, pkt []byte) {
	t.Helper()
	var sum uint32
	for i := 0; i < 20; i += 2 {
		if i == 10 {
			continue
		}
		sum += uint32(binary.BigEndian.Uint16(pkt[i : i+2]))
	}
	for sum>>16 != 0 {
		sum = (sum & 0xffff) + (sum >> 16)
	}
	if ^uint16(sum) != binary.BigEndian.Uint16(pkt[10:12]) {
		t.Fatalf("bad IPv4 header checksum: got %x", binary.BigEndian.Uint16(pkt[10:12]))
	}
}

func verifyL4Checksum(t *testing.T, pkt []byte) {
	t.Helper()
	proto := pkt[9]
	ihl := int(pkt[0]&0x0f) * 4
	b := pkt[ihl:]
	var sum uint32
	for i := 12; i < 20; i += 2 {
		sum += uint32(binary.BigEndian.Uint16(pkt[i : i+2]))
	}
	sum += uint32(proto)
	sum += uint32(len(b))
	off := 0
	if proto == 6 {
		off = 16
	} else {
		off = 6
	}
	for i := 0; i < len(b); i += 2 {
		if i == off {
			continue
		}
		if i+1 < len(b) {
			sum += uint32(binary.BigEndian.Uint16(b[i : i+2]))
		} else {
			sum += uint32(b[i]) << 8
		}
	}
	for sum>>16 != 0 {
		sum = (sum & 0xffff) + (sum >> 16)
	}
	var stored uint16
	if proto == 6 {
		stored = binary.BigEndian.Uint16(b[16:18])
	} else {
		stored = binary.BigEndian.Uint16(b[6:8])
		if stored == 0 {
			return
		}
	}
	if ^uint16(sum) != stored {
		t.Fatalf("bad L4 checksum for proto %d: got %x stored %x", proto, ^uint16(sum), stored)
	}
}

var (
	tetherAddr = [4]byte{192, 0, 2, 2}
	tunnelAddr = [4]byte{100, 64, 0, 5}
	remoteAddr = [4]byte{10, 1, 2, 3}
)

func TestTetherNATOutboundInboundTCP(t *testing.T) {
	n := newTetherNAT(netip.AddrFrom4(tunnelAddr))
	l4 := l4TCPUDP(6, 40000, 80, []byte("hello"), tetherAddr, remoteAddr)
	pkt := buildIPv4(6, tetherAddr, remoteAddr, l4)
	n.LearnSource(pkt)

	if !n.Outbound(pkt) {
		t.Fatal("outbound dropped")
	}
	if !IPv4SourceEquals(pkt, tunnelAddr) {
		t.Fatal("source not rewritten")
	}
	verifyIPv4Checksum(t, pkt)
	verifyL4Checksum(t, pkt)

	replyL4 := l4TCPUDP(6, 80, 40000, []byte("world"), remoteAddr, tunnelAddr)
	reply := buildIPv4(6, remoteAddr, tunnelAddr, replyL4)
	if !n.Inbound(reply) {
		t.Fatal("inbound not matched")
	}
	if !IPv4DestEquals(reply, tetherAddr) {
		t.Fatal("dest not rewritten")
	}
	verifyIPv4Checksum(t, reply)
	verifyL4Checksum(t, reply)

	// A reply to a port that is not a tether flow stays on the VPN TUN.
	other := buildIPv4(6, remoteAddr, tunnelAddr, l4TCPUDP(6, 80, 41000, []byte("x"), remoteAddr, tunnelAddr))
	if n.Inbound(other) {
		t.Fatal("unrelated flow matched")
	}
}

func TestTetherNATUDPICMPAndDrops(t *testing.T) {
	n := newTetherNAT(netip.AddrFrom4(tunnelAddr))
	udp := buildIPv4(17, tetherAddr, remoteAddr, l4TCPUDP(17, 5353, 53, []byte("q"), tetherAddr, remoteAddr))
	n.LearnSource(udp)
	if !n.Outbound(udp) || !IPv4SourceEquals(udp, tunnelAddr) {
		t.Fatal("udp not rewritten")
	}
	verifyL4Checksum(t, udp)
	reply := buildIPv4(17, remoteAddr, tunnelAddr, l4TCPUDP(17, 53, 5353, []byte("a"), remoteAddr, tunnelAddr))
	if !n.Inbound(reply) || !IPv4DestEquals(reply, tetherAddr) {
		t.Fatal("udp reply not matched")
	}
	verifyL4Checksum(t, reply)

	// ICMP echo request/reply
	icmp := func(typ byte, id uint16) []byte {
		b := make([]byte, 8)
		b[0] = typ
		binary.BigEndian.PutUint16(b[4:6], id)
		return b
	}
	req := buildIPv4(1, tetherAddr, remoteAddr, icmp(8, 0x1234))
	if !n.Outbound(req) || !IPv4SourceEquals(req, tunnelAddr) {
		t.Fatal("icmp not rewritten")
	}
	rep := buildIPv4(1, remoteAddr, tunnelAddr, icmp(0, 0x1234))
	if !n.Inbound(rep) || !IPv4DestEquals(rep, tetherAddr) {
		t.Fatal("icmp reply not matched")
	}
	// IPv6 and unknown protocols are dropped.
	v6 := make([]byte, 40)
	v6[0] = 0x60
	if n.Outbound(v6) {
		t.Fatal("IPv6 must be dropped")
	}
	gre := buildIPv4(47, tetherAddr, remoteAddr, make([]byte, 8))
	if n.Outbound(gre) {
		t.Fatal("untracked protocol must be dropped")
	}
	if !n.IsTetherDestination(buildIPv4(17, remoteAddr, tetherAddr, make([]byte, 8))) {
		t.Fatal("tether destination not recognized")
	}
	if n.IsTetherDestination(buildIPv4(17, remoteAddr, tunnelAddr, make([]byte, 8))) {
		t.Fatal("tunnel destination misclassified")
	}
}

func IPv4DestEquals(pkt []byte, addr [4]byte) bool {
	return pkt[16] == addr[0] && pkt[17] == addr[1] && pkt[18] == addr[2] && pkt[19] == addr[3]
}

// fakeTun is an in-memory tun.Device holding a queue of packets read by the
// MiddleDevice pump and recording packets written to it.
type fakeTun struct {
	name    string
	in      chan []byte
	mu      sync.Mutex
	out     [][]byte
	events  chan tun.Event
	closed  chan struct{}
	once    sync.Once
}

func newFakeTun(name string) *fakeTun {
	return &fakeTun{name: name, in: make(chan []byte, 16), events: make(chan tun.Event), closed: make(chan struct{})}
}

func (f *fakeTun) File() *os.File { return nil }
func (f *fakeTun) Read(bufs [][]byte, sizes []int, offset int) (int, error) {
	select {
	case pkt, ok := <-f.in:
		if !ok {
			return 0, io.EOF
		}
		n := copy(bufs[0][offset:], pkt)
		sizes[0] = n
		return 1, nil
	case <-f.closed:
		return 0, io.EOF
	}
}
func (f *fakeTun) Write(bufs [][]byte, offset int) (int, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	for _, b := range bufs {
		cp := append([]byte(nil), b[offset:]...)
		f.out = append(f.out, cp)
	}
	return len(bufs), nil
}
func (f *fakeTun) MTU() (int, error)    { return 1280, nil }
func (f *fakeTun) Name() (string, error) { return f.name, nil }
func (f *fakeTun) Events() <-chan tun.Event { return f.events }
func (f *fakeTun) BatchSize() int        { return 1 }
func (f *fakeTun) Close() error {
	f.once.Do(func() { close(f.closed) })
	return nil
}
func (f *fakeTun) written() [][]byte {
	f.mu.Lock()
	defer f.mu.Unlock()
	out := f.out
	f.out = nil
	return out
}

func TestMiddleDeviceTetherRouting(t *testing.T) {
	primary := newFakeTun("tun0")
	tether := newFakeTun("testtun0")
	d := NewMiddleDevice(primary)
	if err := d.AddTetherDevice(tether, netip.AddrFrom4(tunnelAddr)); err != nil {
		t.Fatal(err)
	}
	defer d.Close()

	// Drain the probe packet the pump reads to learn the tether TUN's address.
	probe := buildIPv4(17, tetherAddr, remoteAddr, l4TCPUDP(17, 1, 2, []byte("probe"), tetherAddr, remoteAddr))
	tether.in <- probe
	probeBufs := [][]byte{make([]byte, 2048)}
	probeSizes := []int{0}
	if n, err := d.Read(probeBufs, probeSizes, 16); err != nil || n != 1 {
		t.Fatalf("probe read: n=%d err=%v", n, err)
	}

	// Client packet arrives on the tether TUN: SNATed and read by WireGuard.
	client := buildIPv4(17, tetherAddr, remoteAddr, l4TCPUDP(17, 5000, 53, []byte("q"), tetherAddr, remoteAddr))
	tether.in <- client
	bufs := [][]byte{make([]byte, 2048)}
	sizes := []int{0}
	n, err := d.Read(bufs, sizes, 16)
	if err != nil || n != 1 {
		t.Fatalf("read: n=%d err=%v", n, err)
	}
	pkt := bufs[0][16 : 16+sizes[0]]
	if !IPv4SourceEquals(pkt, tunnelAddr) {
		t.Fatal("tether packet not SNATed in MiddleDevice.Read")
	}

	// WireGuard passes packets with a 16-byte transport headroom.
	pad := func(p []byte) []byte {
		b := make([]byte, 16+len(p))
		copy(b[16:], p)
		return b
	}

	// Reply from WireGuard for the tether flow goes back out the tether TUN.
	reply := pad(buildIPv4(17, remoteAddr, tunnelAddr, l4TCPUDP(17, 53, 5000, []byte("a"), remoteAddr, tunnelAddr)))
	if _, err := d.Write([][]byte{reply}, 16); err != nil {
		t.Fatal(err)
	}
	got := tether.written()
	if len(got) != 1 || !IPv4DestEquals(got[0], tetherAddr) {
		t.Fatalf("expected 1 packet on tether with rewritten dst, got %v", got)
	}
	if len(primary.written()) != 0 {
		t.Fatal("tether reply leaked to primary TUN")
	}

	// Reply for the phone's own traffic stays on the primary TUN.
	phone := pad(buildIPv4(17, remoteAddr, tunnelAddr, l4TCPUDP(17, 53, 6000, []byte("p"), remoteAddr, tunnelAddr)))
	if _, err := d.Write([][]byte{phone}, 16); err != nil {
		t.Fatal(err)
	}
	if len(primary.written()) != 1 || len(tether.written()) != 0 {
		t.Fatal("phone reply misrouted")
	}

	// DNS proxy reply addressed to the tether TUN's address goes to the tether TUN.
	dnsReply := pad(buildIPv4(17, [4]byte{100, 64, 0, 250}, tetherAddr, l4TCPUDP(17, 53, 5000, []byte("a"), [4]byte{100, 64, 0, 250}, tetherAddr)))
	if _, err := d.WriteToTun([][]byte{dnsReply}, 16); err != nil {
		t.Fatal(err)
	}
	got = tether.written()
	if len(got) != 1 || !IPv4DestEquals(got[0], tetherAddr) {
		t.Fatal("DNS reply to tether address misrouted")
	}

	// A DNS query to a rule-matched destination from the tether is intercepted
	// before SNAT (handler sees the original source).
	var seenSrc [4]byte
	d.AddRule(netip.AddrFrom4([4]byte{100, 64, 0, 250}), func(p []byte) bool {
		copy(seenSrc[:], p[12:16])
		return true
	})
	dnsQuery := buildIPv4(17, tetherAddr, [4]byte{100, 64, 0, 250}, l4TCPUDP(17, 5001, 53, []byte("q"), tetherAddr, [4]byte{100, 64, 0, 250}))
	tether.in <- dnsQuery
	bufs2 := [][]byte{make([]byte, 2048)}
	sizes2 := []int{0}
	// Handled packets are consumed by the rule and never reach WireGuard.
	if n, err := d.Read(bufs2, sizes2, 16); err != nil || n != 0 {
		t.Fatalf("rule read: n=%d err=%v", n, err)
	}
	if seenSrc != tetherAddr {
		t.Fatalf("rule handler saw source %v, want %v", seenSrc, tetherAddr)
	}

	d.RemoveTetherDevice()
}
