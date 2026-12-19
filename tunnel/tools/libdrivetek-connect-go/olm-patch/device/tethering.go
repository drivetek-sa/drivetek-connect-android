package device

import (
	"encoding/binary"
	"fmt"
	"net/netip"
	"sync"
	"time"

	"github.com/fosrl/newt/logger"
	"golang.zx2c4.com/wireguard/tun"
)

// Tethering support for the MiddleDevice.
//
// Android tethering (Wi-Fi hotspot and USB) does not route forwarded client
// traffic through an app's VpnService interface. The Drivetek Connect Android
// client asks Android (through a privileged Shizuku shell service) to publish
// a test network backed by a second kernel TUN and to prefer test networks for
// tethering. Packets read from that TUN are fed into the same WireGuard device
// as the VPN TUN, so tethering inherits the tunnel's peers, routes (private
// resources and the exit node) and DNS proxy.
//
// WireGuard sites only accept packets whose source is the client's tunnel IP,
// while Android's tethering NAT rewrites tethered packets to the test TUN's own
// documentation address (192.0.2.2). TetherNAT therefore source-NATs tracked
// tethering flows onto the tunnel IP on the way into WireGuard and reverses
// the translation on the way back.

const (
	tetherMaxFlows        = 65536
	tetherPruneThreshold  = 1024
	tetherFlowRefreshFreq = time.Minute
)

// tetherFlowTTL bounds how long a flow entry is honored without traffic in
// either direction. It is a var so tests can shorten it.
var tetherFlowTTL = 30 * time.Minute

type tetherFlowKey struct {
	proto      uint8
	clientPort uint16 // TCP/UDP source port of the tethering client (ICMP echo id)
	remote     [4]byte
	remotePort uint16
}

type tetherFlow struct {
	clientIP [4]byte
	lastSeen time.Time
}

// TetherNAT tracks flows arriving from the tethering TUN and translates their
// source address to the tunnel IP and replies back again.
type TetherNAT struct {
	mu        sync.Mutex
	tunnelIP  [4]byte
	hasTunnel bool
	tetherSrc netip.Addr
	flows     map[tetherFlowKey]tetherFlow
}

func newTetherNAT(tunnelIP netip.Addr) *TetherNAT {
	n := &TetherNAT{flows: make(map[tetherFlowKey]tetherFlow)}
	if tunnelIP.IsValid() && tunnelIP.Is4() {
		n.tunnelIP = tunnelIP.As4()
		n.hasTunnel = true
	}
	return n
}

// LearnSource records the source address tethering NAT stamps on packets read
// from the tethering TUN (the test TUN's own address).
func (n *TetherNAT) LearnSource(packet []byte) {
	if len(packet) < 20 || packet[0]>>4 != 4 {
		return
	}
	addr := [4]byte{packet[12], packet[13], packet[14], packet[15]}
	if addr == ([4]byte{}) {
		return
	}
	n.mu.Lock()
	if !n.tetherSrc.IsValid() {
		n.tetherSrc = netip.AddrFrom4(addr)
	}
	n.mu.Unlock()
}

// HasTether reports whether a source address has been learned from the tethering TUN.
func (n *TetherNAT) HasTether() bool {
	n.mu.Lock()
	defer n.mu.Unlock()
	return n.tetherSrc.IsValid()
}

// IsTetherDestination reports whether packet is addressed to the tethering TUN.
func (n *TetherNAT) IsTetherDestination(packet []byte) bool {
	if len(packet) < 20 || packet[0]>>4 != 4 {
		return false
	}
	n.mu.Lock()
	defer n.mu.Unlock()
	if !n.tetherSrc.IsValid() || !n.tetherSrc.Is4() {
		return false
	}
	b := n.tetherSrc.As4()
	return packet[16] == b[0] && packet[17] == b[1] && packet[18] == b[2] && packet[19] == b[3]
}

// Outbound translates a packet read from the tethering TUN: it records the
// flow and rewrites the source address to the tunnel IP. It returns false for
// packets that cannot be tracked (and must be dropped, never sent untranslated).
func (n *TetherNAT) Outbound(packet []byte) bool {
	if len(packet) < 20 || packet[0]>>4 != 4 {
		return false
	}
	ihl := int(packet[0]&0x0f) * 4
	if ihl < 20 || len(packet) < ihl+8 {
		return false
	}
	proto := packet[9]
	src := [4]byte{packet[12], packet[13], packet[14], packet[15]}
	dst := [4]byte{packet[16], packet[17], packet[18], packet[19]}

	var key tetherFlowKey
	switch proto {
	case 6: // TCP
		if len(packet) < ihl+20 {
			return false
		}
		key = tetherFlowKey{
			proto:      proto,
			clientPort: binary.BigEndian.Uint16(packet[ihl : ihl+2]),
			remote:     dst,
			remotePort: binary.BigEndian.Uint16(packet[ihl+2 : ihl+4]),
		}
	case 17: // UDP
		key = tetherFlowKey{
			proto:      proto,
			clientPort: binary.BigEndian.Uint16(packet[ihl : ihl+2]),
			remote:     dst,
			remotePort: binary.BigEndian.Uint16(packet[ihl+2 : ihl+4]),
		}
	case 1: // ICMP echo request
		if packet[ihl] != 8 {
			return false
		}
		key = tetherFlowKey{
			proto:      1,
			clientPort: binary.BigEndian.Uint16(packet[ihl+4 : ihl+6]),
			remote:     dst,
		}
	default:
		return false
	}

	n.mu.Lock()
	if !n.hasTunnel {
		n.mu.Unlock()
		return false
	}
	now := time.Now()
	if flow, ok := n.flows[key]; !ok || now.Sub(flow.lastSeen) > tetherFlowRefreshFreq {
		if !ok {
			n.pruneLocked(now)
		}
		n.flows[key] = tetherFlow{clientIP: src, lastSeen: now}
	}
	tunnelIP := n.tunnelIP
	n.mu.Unlock()

	FixIPv4Source(packet, tunnelIP)
	return true
}

// Inbound reports whether a packet coming back from WireGuard belongs to a
// tracked tethering flow. If so it rewrites the destination from the tunnel IP
// back to the tethering client's NAT address, so the caller writes it to the
// tethering TUN rather than the VPN TUN.
func (n *TetherNAT) Inbound(packet []byte) bool {
	if len(packet) < 20 || packet[0]>>4 != 4 {
		return false
	}
	ihl := int(packet[0]&0x0f) * 4
	if ihl < 20 || len(packet) < ihl+8 {
		return false
	}
	proto := packet[9]
	dst := [4]byte{packet[16], packet[17], packet[18], packet[19]}
	src := [4]byte{packet[12], packet[13], packet[14], packet[15]}

	var key tetherFlowKey
	switch proto {
	case 6: // TCP
		if len(packet) < ihl+20 {
			return false
		}
		key = tetherFlowKey{
			proto:      proto,
			clientPort: binary.BigEndian.Uint16(packet[ihl+2 : ihl+4]),
			remote:     src,
			remotePort: binary.BigEndian.Uint16(packet[ihl : ihl+2]),
		}
	case 17: // UDP
		key = tetherFlowKey{
			proto:      proto,
			clientPort: binary.BigEndian.Uint16(packet[ihl+2 : ihl+4]),
			remote:     src,
			remotePort: binary.BigEndian.Uint16(packet[ihl : ihl+2]),
		}
	case 1: // ICMP echo reply
		if packet[ihl] != 0 {
			return false
		}
		key = tetherFlowKey{
			proto:      1,
			clientPort: binary.BigEndian.Uint16(packet[ihl+4 : ihl+6]),
			remote:     src,
		}
	default:
		return false
	}

	n.mu.Lock()
	defer n.mu.Unlock()
	if dst != n.tunnelIP || !n.hasTunnel {
		return false
	}
	flow, ok := n.flows[key]
	if !ok {
		return false
	}
	now := time.Now()
	if now.Sub(flow.lastSeen) > tetherFlowTTL {
		delete(n.flows, key)
		return false
	}
	if now.Sub(flow.lastSeen) > tetherFlowRefreshFreq {
		n.flows[key] = tetherFlow{clientIP: flow.clientIP, lastSeen: now}
	}
	FixIPv4Dest(packet, flow.clientIP)
	return true
}

func (n *TetherNAT) pruneLocked(now time.Time) {
	if len(n.flows) < tetherPruneThreshold {
		return
	}
	if len(n.flows) > tetherMaxFlows {
		n.flows = make(map[tetherFlowKey]tetherFlow)
		return
	}
	for key, flow := range n.flows {
		if now.Sub(flow.lastSeen) > tetherFlowTTL {
			delete(n.flows, key)
		}
	}
}

// AddTetherDevice attaches a second kernel TUN device to the middle device.
// Its packets are read alongside the VPN TUN's, source-NATed onto tunnelIP, and
// replies for its flows are written back to it. The device replaces any
// previous tether device; the primary TUN is untouched.
func (d *MiddleDevice) AddTetherDevice(device tun.Device, tunnelIP netip.Addr) error {
	if !tunnelIP.IsValid() || !tunnelIP.Is4() {
		return fmt.Errorf("tunnel IPv4 address is not available")
	}
	d.mu.Lock()
	if d.closed.Load() {
		d.mu.Unlock()
		_ = device.Close()
		return fmt.Errorf("middle device is closed")
	}
	toClose := d.tether
	cad := newCloseAwareDevice(device)
	d.tether = cad
	d.tetherNAT = newTetherNAT(tunnelIP)
	d.mu.Unlock()

	go d.pump(cad, true)

	if toClose != nil {
		if err := toClose.Close(); err != nil {
			logger.Debug("MiddleDevice: Error closing previous tether device: %v", err)
		}
	}
	return nil
}

// RemoveTetherDevice detaches and closes the tethering TUN, if any. The
// primary VPN TUN keeps working.
func (d *MiddleDevice) RemoveTetherDevice() {
	d.mu.Lock()
	dev := d.tether
	d.tether = nil
	d.tetherNAT = nil
	d.mu.Unlock()
	if dev != nil {
		if err := dev.Close(); err != nil {
			logger.Debug("MiddleDevice: Error closing tether device: %v", err)
		}
	}
}
