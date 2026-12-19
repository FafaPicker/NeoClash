//go:build windows

package neoclashcore

import "syscall"

// closeRawFd keeps desktop Windows unit tests compilable alongside Android unix builds.
func closeRawFd(fd int) error {
	if fd < 0 {
		return nil
	}
	return syscall.Close(syscall.Handle(fd))
}
