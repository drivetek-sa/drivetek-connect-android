package olm

import (
	"fmt"
	"syscall"

	olmDevice "github.com/fosrl/olm/device"
)

// AddTetherDevice attaches a second kernel TUN file descriptor (Android's
// tethering test network) to the running tunnel. Its traffic shares the
// tunnel's WireGuard device, peers, routes and DNS proxy; packets are
// source-NATed to the client's tunnel IP so sites accept them. The tunnel must
// be running (StartTunnel has established o.middleDev). olm takes ownership of
// fd, including on error.
func (o *Olm) AddTetherDevice(fd uint32) error {
	closeFD := func() { _ = syscall.Close(int(fd)) }

	if o.middleDev == nil {
		closeFD()
		return fmt.Errorf("tunnel is not running")
	}
	if o.tunnelConfig.MTU == 0 {
		closeFD()
		return fmt.Errorf("tunnel MTU is not set")
	}
	if !o.primaryTunnelIP.IsValid() || !o.primaryTunnelIP.Is4() {
		closeFD()
		return fmt.Errorf("tunnel IPv4 address is not available")
	}
	tdev, err := olmDevice.CreateTUNFromFD(fd, o.tunnelConfig.MTU)
	if err != nil {
		closeFD()
		return fmt.Errorf("failed to create tether TUN device from fd: %v", err)
	}
	// AddTetherDevice closes tdev (and with it fd) itself when it rejects the
	// device, for example because the tunnel stopped concurrently.
	if err := o.middleDev.AddTetherDevice(tdev, o.primaryTunnelIP); err != nil {
		return err
	}
	return nil
}

// RemoveTetherDevice detaches the tethering TUN from the running tunnel.
func (o *Olm) RemoveTetherDevice() {
	if o.middleDev != nil {
		o.middleDev.RemoveTetherDevice()
	}
}
