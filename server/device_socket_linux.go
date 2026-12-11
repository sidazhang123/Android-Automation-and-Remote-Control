package main

import (
	"errors"
	"fmt"
	"net"
	"os"
	"path/filepath"
	"syscall"
	"time"
)

// The run directory is owned by this service and grants nginx traversal.
// Lock the directory across stale-socket checks and bind so concurrent starts serialize.
func listenDeviceSocket(path string) (net.Listener, error) {
	dir, err := os.OpenFile(filepath.Dir(path), os.O_RDONLY|syscall.O_DIRECTORY|syscall.O_NOFOLLOW, 0)
	if err != nil {
		return nil, err
	}
	defer dir.Close()
	info, err := dir.Stat()
	if err != nil {
		return nil, err
	}
	if info.Sys().(*syscall.Stat_t).Uid != uint32(os.Geteuid()) || info.Mode().Perm()&0027 != 0 {
		return nil, errors.New("device socket directory must be owned by the service and restrict writes and other access")
	}
	if err := syscall.Flock(int(dir.Fd()), syscall.LOCK_EX|syscall.LOCK_NB); err != nil {
		return nil, fmt.Errorf("lock device socket directory: %w", err)
	}
	existing, err := os.Lstat(path)
	if err == nil {
		if existing.Mode()&os.ModeSocket == 0 {
			return nil, errors.New("device socket path already exists and is not a socket")
		}
		conn, err := net.DialTimeout("unix", path, 250*time.Millisecond)
		if err == nil {
			conn.Close()
			return nil, errors.New("device socket is already listening")
		}
		if !errors.Is(err, syscall.ECONNREFUSED) {
			return nil, fmt.Errorf("cannot verify stale device socket: %w", err)
		}
		again, err := os.Lstat(path)
		if err != nil || !os.SameFile(existing, again) {
			return nil, errors.New("device socket changed while verifying stale listener")
		}
		if err := os.Remove(path); err != nil {
			return nil, err
		}
	} else if !errors.Is(err, os.ErrNotExist) {
		return nil, err
	}
	listener, err := net.ListenUnix("unix", &net.UnixAddr{Name: path, Net: "unix"})
	if err != nil {
		return nil, err
	}
	if err := os.Chmod(path, 0660); err != nil {
		listener.Close()
		return nil, err
	}
	return listener, nil
}
