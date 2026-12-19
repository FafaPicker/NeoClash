//go:build unix

package neoclashcore

import "golang.org/x/sys/unix"

// closeRawFd releases a duplicated TUN descriptor on Unix/Android when Go startup fails
// before mihomo takes ownership, preventing descriptor leaks across restarts.
func closeRawFd(fd int) error {
	if fd < 0 {
		return nil
	}
	return unix.Close(fd)
}
