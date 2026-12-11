package main

import (
	"errors"
	"net"
	"os"
	"path/filepath"
	"testing"
)

func TestDeviceUnixSocketLifecycle(t *testing.T) {
	dir := t.TempDir()
	if err := os.Chmod(dir, 0700); err != nil {
		t.Fatal(err)
	}
	p := filepath.Join(dir, "device.sock")
	target := filepath.Join(dir, "keep")
	if err := os.WriteFile(target, []byte("keep"), 0600); err != nil {
		t.Fatal(err)
	}
	if _, err := listenDeviceSocket(target); err == nil {
		t.Fatal("replaced a regular file")
	}
	if err := os.Symlink(target, p); err != nil {
		t.Fatal(err)
	}
	if _, err := listenDeviceSocket(p); err == nil {
		t.Fatal("replaced a symlink")
	}
	if link, err := os.Readlink(p); err != nil || link != target {
		t.Fatal("changed symlink")
	}
	if err := os.Remove(p); err != nil {
		t.Fatal(err)
	}
	old, err := net.ListenUnix("unix", &net.UnixAddr{Name: p, Net: "unix"})
	if err != nil {
		t.Fatal(err)
	}
	old.SetUnlinkOnClose(false)
	defer old.Close()
	if _, err := listenDeviceSocket(p); err == nil {
		t.Fatal("replaced a live listener")
	}
	if err := old.Close(); err != nil {
		t.Fatal(err)
	}
	for range 2 {
		listener, err := listenDeviceSocket(p)
		if err != nil {
			t.Fatal(err)
		}
		info, err := os.Lstat(p)
		if err != nil || info.Mode()&os.ModeSocket == 0 || info.Mode().Perm() != 0660 {
			t.Fatal("invalid device socket permissions")
		}
		conn, err := net.Dial("unix", p)
		if err != nil {
			t.Fatal(err)
		}
		conn.Close()
		listener.Close()
		if _, err := os.Lstat(p); !errors.Is(err, os.ErrNotExist) {
			t.Fatal("closed socket path still exists")
		}
	}
	if data, err := os.ReadFile(target); err != nil || string(data) != "keep" {
		t.Fatal("changed regular file")
	}
}
