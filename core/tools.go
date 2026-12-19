//go:build tools

package coretools

// Retain golang.org/x/mobile/bind in go.mod across go mod tidy runs for gomobile bind.
import _ "golang.org/x/mobile/bind"
