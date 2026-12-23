package neoclashcore

import (
	"crypto/sha256"
	"errors"
	"fmt"
	"net"
	"os"
	"path/filepath"
	"runtime"
	"runtime/debug"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/metacubex/mihomo/component/auth"
	"github.com/metacubex/mihomo/component/resolver"
	"github.com/metacubex/mihomo/config"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/hub/executor"
	"github.com/metacubex/mihomo/hub/route"
	"github.com/metacubex/mihomo/listener"
	"github.com/metacubex/mihomo/tunnel"
	"github.com/metacubex/mihomo/tunnel/statistic"
)

const (
	defaultGoGC          = 50
	defaultMemLimitMB    = 180
	controllerReadyLimit = 500 * time.Millisecond
	postApplyScavengeDelay = 3 * time.Second
)

type stagedParsedConfig struct {
	path string
	hash [sha256.Size]byte
	cfg  *config.Config
}

var (
	initOnce         sync.Once
	initErr          error
	coreMu           sync.Mutex
	stageMu          sync.Mutex
	secretMu         sync.RWMutex
	memCtrlSecret    string
	memProxySecret   string
	stagedCfg        *stagedParsedConfig
	running          atomic.Bool
	applySeq         atomic.Uint64
	scavengeTimer    *time.Timer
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

// BuildConfig runs the 4-stage YAML override pipeline, validates via mihomo parser, writes atomically,
// and stages the parsed *config.Config for single-use consumption by ApplyTunConfig.
func BuildConfig(basePath string, outPath string, overrideJson string) error {
	baseYAML, err := os.ReadFile(basePath)
	if err != nil {
		return fmt.Errorf("read base yaml: %w", err)
	}
	opts, err := ParseOverrideOptions(overrideJson)
	if err != nil {
		return err
	}
	setSessionSecrets(opts.ControllerSecret, opts.ProxySecret)
	if !opts.AllowGeoSite && hasLocalGeoSite() {
		opts.AllowGeoSite = true
	}
	patched, err := PatchConfigBytes(baseYAML, opts)
	if err != nil {
		return err
	}
	parsedCfg, err := executor.ParseWithBytes(patched)
	if err != nil {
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
	storeStagedConfig(outPath, sha256.Sum256(patched), parsedCfg)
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
	cfg := takeStagedConfig(runtimeYamlPath, sha256.Sum256(raw))
	if cfg == nil {
		cfg, err = executor.ParseWithBytes(raw)
		if err != nil {
			_ = closeRawFd(detachedFd)
			return 0, fmt.Errorf("parse runtime yaml: %w", err)
		}
	}

	if detachedFd >= 0 {
		cfg.General.Tun.Enable = true
		cfg.General.Tun.FileDescriptor = detachedFd
	} else {
		// Desktop tests without an Android TUN descriptor run with TUN disabled.
		cfg.General.Tun.Enable = false
		cfg.General.Tun.FileDescriptor = 0
	}

	// Enforce loopback-only inbound and inject ephemeral auth secrets solely in memory.
	cfg.General.Inbound.AllowLan = false
	cfg.General.Inbound.BindAddress = "127.0.0.1"
	ctrlSecret, proxySecret := getSessionSecrets()
	if ctrlSecret != "" {
		if cfg.Controller == nil {
			cfg.Controller = &config.Controller{}
		}
		cfg.Controller.Secret = ctrlSecret
	}
	if proxySecret != "" {
		cfg.Users = []auth.AuthUser{{User: "neoclash", Pass: proxySecret}}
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
	schedulePostApplyScavengeLocked()
	return port, nil
}

// SuspendCore drops the core into a zero-listener dormant state and returns freed heap pages to the OS.
func SuspendCore() error {
	coreMu.Lock()
	defer coreMu.Unlock()

	cancelPostApplyScavengeLocked()
	clearStagedConfig()
	setSessionSecrets("", "")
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

// SetMode switches mihomo's tunnel mode in memory while keeping Android embedMode enabled
// (which blocks PATCH /configs with HTTP 405), and closes all active TUN connections on change.
func SetMode(mode string) error {
	normalized := strings.ToLower(strings.TrimSpace(mode))
	target, ok := tunnel.ModeMapping[normalized]
	if !ok {
		return fmt.Errorf("invalid proxy mode: %q", mode)
	}
	coreMu.Lock()
	defer coreMu.Unlock()
	if !running.Load() {
		return errors.New("core is not running")
	}
	if tunnel.Mode() != target {
		tunnel.SetMode(target)
		closeAllActiveConnections()
	}
	return nil
}

// CloseStaleGroupConnections closes active connections traversing groupName whose leaf outbound
// differs from targetName's resolved leaf node, keeping connections that still hit the same node.
func CloseStaleGroupConnections(groupName string, targetName string) int {
	coreMu.Lock()
	defer coreMu.Unlock()
	if !running.Load() || groupName == "" || targetName == "" || statistic.DefaultManager == nil {
		return 0
	}
	newLeaf := resolveLeafNodeName(targetName)
	closed := 0
	statistic.DefaultManager.Range(func(c statistic.Tracker) bool {
		info := c.Info()
		if info == nil {
			return true
		}
		if shouldCloseConnectionForGroupSwitch(info.Chain, groupName, newLeaf) {
			_ = c.Close()
			closed++
		}
		return true
	})
	return closed
}

// resolveLeafNodeName follows deterministic group selections with touch=false to avoid triggering
// lazy health checks; LoadBalance returns empty so callers close conservatively.
func resolveLeafNodeName(startName string) string {
	proxies := tunnel.Proxies()
	cur, ok := proxies[startName]
	if !ok || cur == nil {
		return startName
	}
	visited := make(map[string]struct{}, 8)
	for cur != nil {
		if cur.Type() == C.LoadBalance {
			return ""
		}
		name := cur.Name()
		if _, seen := visited[name]; seen {
			return name
		}
		visited[name] = struct{}{}
		next := cur.Unwrap(nil, false)
		if next == nil || next.Name() == name {
			return name
		}
		cur = next
	}
	return startName
}

func shouldCloseConnectionForGroupSwitch(chains []string, groupName, newLeaf string) bool {
	if groupName == "" || len(chains) == 0 {
		return false
	}
	traversed := false
	for _, entry := range chains {
		if entry == groupName {
			traversed = true
			break
		}
	}
	if !traversed {
		return false
	}
	if newLeaf == "" {
		return true
	}
	return chains[0] != newLeaf
}

// FreeMemory triggers GC and returns unused physical pages to Android on memory pressure callbacks.
func FreeMemory() {
	clearStagedConfig()
	runtime.GC()
	debug.FreeOSMemory()
}

func hasLocalGeoSite() bool {
	candidates := []string{C.Path.GeoSite()}
	if home := C.Path.HomeDir(); home != "" {
		candidates = append(
			candidates,
			filepath.Join(home, "geosite.dat"),
			filepath.Join(home, "GeoSite.dat"),
		)
	}
	for _, p := range candidates {
		if p == "" {
			continue
		}
		if info, err := os.Stat(p); err == nil && !info.IsDir() && info.Size() > 0 {
			return true
		}
	}
	return false
}

func storeStagedConfig(path string, hash [sha256.Size]byte, cfg *config.Config) {
	stageMu.Lock()
	stagedCfg = &stagedParsedConfig{
		path: filepath.Clean(path),
		hash: hash,
		cfg:  cfg,
	}
	stageMu.Unlock()
}

func takeStagedConfig(path string, hash [sha256.Size]byte) *config.Config {
	stageMu.Lock()
	defer stageMu.Unlock()
	if stagedCfg == nil {
		return nil
	}
	candidate := stagedCfg
	// Always consume or clear so stale parsed trees never remain pinned in memory.
	stagedCfg = nil
	if candidate.path == filepath.Clean(path) && candidate.hash == hash {
		return candidate.cfg
	}
	return nil
}

func clearStagedConfig() {
	stageMu.Lock()
	stagedCfg = nil
	stageMu.Unlock()
}

func setSessionSecrets(ctrlSecret, proxySecret string) {
	secretMu.Lock()
	memCtrlSecret = ctrlSecret
	memProxySecret = proxySecret
	secretMu.Unlock()
}

func getSessionSecrets() (string, string) {
	secretMu.RLock()
	defer secretMu.RUnlock()
	return memCtrlSecret, memProxySecret
}

// Return short-lived YAML/rule parsing spikes to the OS once startup settles.
func schedulePostApplyScavengeLocked() {
	cancelPostApplyScavengeLocked()
	seq := applySeq.Add(1)
	scavengeTimer = time.AfterFunc(postApplyScavengeDelay, func() {
		if running.Load() && applySeq.Load() == seq {
			FreeMemory()
		}
	})
}

func cancelPostApplyScavengeLocked() {
	applySeq.Add(1)
	if scavengeTimer != nil {
		scavengeTimer.Stop()
		scavengeTimer = nil
	}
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
