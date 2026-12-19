package neoclashcore

import (
	"errors"
	"fmt"
	"net"
	"os"
	"path/filepath"
	"runtime"
	"runtime/debug"
	"sync"
	"sync/atomic"
	"time"

	"github.com/metacubex/mihomo/component/resolver"
	"github.com/metacubex/mihomo/config"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/hub/executor"
	"github.com/metacubex/mihomo/hub/route"
	"github.com/metacubex/mihomo/listener"
)

const (
	defaultGoGC          = 50
	defaultMemLimitMB    = 180
	controllerReadyLimit = 500 * time.Millisecond
)

var (
	initOnce         sync.Once
	initErr          error
	coreMu           sync.Mutex
	running          atomic.Bool
	activePort       int
	activeSecret     string
	controllerActive bool
)

// InitCore configures process-wide mihomo paths and Go GC/memory limits idempotently.
func InitCore(homeDir string, memLimitMB int64) error {
	if homeDir == "" {
		return errors.New("homeDir must not be empty")
	}
	initOnce.Do(func() {
		if err := os.MkdirAll(homeDir, 0o755); err != nil {
			initErr = fmt.Errorf("create homeDir: %w", err)
			return
		}
		C.SetHomeDir(homeDir)

		debug.SetGCPercent(defaultGoGC)
		if memLimitMB <= 0 {
			memLimitMB = defaultMemLimitMB
		}
		debug.SetMemoryLimit(memLimitMB * 1024 * 1024)
	})
	return initErr
}

// BuildConfig runs the 4-stage YAML override pipeline, validates via mihomo parser, and writes atomically.
func BuildConfig(basePath string, outPath string, overrideJson string) error {
	baseYAML, err := os.ReadFile(basePath)
	if err != nil {
		return fmt.Errorf("read base yaml: %w", err)
	}
	opts, err := ParseOverrideOptions(overrideJson)
	if err != nil {
		return err
	}
	patched, err := PatchConfigBytes(baseYAML, opts)
	if err != nil {
		return err
	}
	if _, err := executor.ParseWithBytes(patched); err != nil {
		return fmt.Errorf("mihomo config validation failed: %w", err)
	}

	if err := os.MkdirAll(filepath.Dir(outPath), 0o755); err != nil {
		return fmt.Errorf("prepare output dir: %w", err)
	}
	tmpPath := outPath + ".tmp"
	if err := os.WriteFile(tmpPath, patched, 0o600); err != nil {
		return fmt.Errorf("write temp config: %w", err)
	}
	if err := os.Rename(tmpPath, outPath); err != nil {
		_ = os.Remove(tmpPath)
		return fmt.Errorf("commit runtime config: %w", err)
	}
	return nil
}

// ApplyTunConfig applies runtimeYamlPath with a caller-duplicated TUN descriptor and starts or reuses
// the loopback REST controller. If startup fails before mihomo takes ownership, detachedFd is closed here.
func ApplyTunConfig(runtimeYamlPath string, detachedFd int) (int, error) {
	coreMu.Lock()
	defer coreMu.Unlock()

	raw, err := os.ReadFile(runtimeYamlPath)
	if err != nil {
		_ = closeRawFd(detachedFd)
		return 0, fmt.Errorf("read runtime yaml: %w", err)
	}
	cfg, err := executor.ParseWithBytes(raw)
	if err != nil {
		_ = closeRawFd(detachedFd)
		return 0, fmt.Errorf("parse runtime yaml: %w", err)
	}

	if detachedFd >= 0 {
		cfg.General.Tun.Enable = true
		cfg.General.Tun.FileDescriptor = detachedFd
	} else {
		// Desktop tests without an Android TUN descriptor run with TUN disabled.
		cfg.General.Tun.Enable = false
		cfg.General.Tun.FileDescriptor = 0
	}

	port, err := ensureControllerLocked(cfg.Controller)
	if err != nil {
		_ = closeRawFd(detachedFd)
		return 0, err
	}

	executor.ApplyConfig(cfg, true)
	if detachedFd >= 0 && !listener.GetTunConf().Enable {
		_ = applyDormantConfig()
		return 0, errors.New("mihomo tun listener failed to start")
	}
	running.Store(true)
	return port, nil
}

// SuspendCore drops the core into a zero-listener dormant state and returns freed heap pages to the OS.
func SuspendCore() error {
	coreMu.Lock()
	defer coreMu.Unlock()

	if err := applyDormantConfig(); err != nil {
		return err
	}
	running.Store(false)
	activePort = 0
	activeSecret = ""
	controllerActive = false

	runtime.GC()
	debug.FreeOSMemory()
	return nil
}

// ResetConnections closes active proxy sessions and clears cached DNS entries after physical network switches.
func ResetConnections() {
	closeAllActiveConnections()
	resolver.ClearCache()
	resolver.ResetConnection()
}

// FreeMemory triggers GC and returns unused physical pages to Android on memory pressure callbacks.
func FreeMemory() {
	runtime.GC()
	debug.FreeOSMemory()
}

// IsRunning reports whether mihomo currently runs an active profile rather than the dormant baseline.
func IsRunning() bool {
	return running.Load()
}

func ensureControllerLocked(ctrl *config.Controller) (int, error) {
	desiredSecret := ""
	desiredAddr := ""
	if ctrl != nil {
		desiredSecret = ctrl.Secret
		desiredAddr = ctrl.ExternalController
	}

	desiredPort := 0
	if desiredAddr != "" {
		_, portStr, err := net.SplitHostPort(desiredAddr)
		if err != nil {
			return 0, fmt.Errorf("invalid external-controller addr %q: %w", desiredAddr, err)
		}
		var parsed int
		if _, err := fmt.Sscanf(portStr, "%d", &parsed); err != nil {
			return 0, fmt.Errorf("invalid controller port %q: %w", portStr, err)
		}
		desiredPort = parsed
	}

	if controllerActive && activePort > 0 && activeSecret == desiredSecret &&
		(desiredPort == 0 || desiredPort == activePort) {
		return activePort, nil
	}

	targetPort := desiredPort
	if targetPort == 0 {
		p, err := allocateLoopbackPort()
		if err != nil {
			return 0, err
		}
		targetPort = p
	}

	listenAddr := fmt.Sprintf("127.0.0.1:%d", targetPort)
	route.ReCreateServer(&route.Config{
		Addr:   listenAddr,
		Secret: desiredSecret,
	})
	if err := waitLoopbackReady(listenAddr, controllerReadyLimit); err != nil {
		return 0, err
	}

	activePort = targetPort
	activeSecret = desiredSecret
	controllerActive = true
	return targetPort, nil
}

func allocateLoopbackPort() (int, error) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return 0, fmt.Errorf("allocate loopback controller port: %w", err)
	}
	port := ln.Addr().(*net.TCPAddr).Port
	_ = ln.Close()
	return port, nil
}

func waitLoopbackReady(addr string, timeout time.Duration) error {
	deadline := time.Now().Add(timeout)
	for time.Now().Before(deadline) {
		conn, err := net.DialTimeout("tcp", addr, 25*time.Millisecond)
		if err == nil {
			_ = conn.Close()
			return nil
		}
		time.Sleep(10 * time.Millisecond)
	}
	return fmt.Errorf("timed out waiting for loopback controller at %s", addr)
}
