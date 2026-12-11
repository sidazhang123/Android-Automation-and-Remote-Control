//go:build !linux

package main

import (
	"errors"
	"net"
)

func listenDeviceSocket(path string) (net.Listener, error) {
	return nil, errors.New("RC_DEVICE_SOCKET requires Linux")
}
