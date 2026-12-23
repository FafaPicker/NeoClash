package neoclashcore

import (
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
	"time"

	"go.yaml.in/yaml/v3"

	"github.com/metacubex/mihomo/component/profile/cachefile"
	"github.com/metacubex/mihomo/tunnel"
)

func TestPatchConfigBytes_RuntimeBatteryDnsAndRules(t *testing.T) {
	baseYAML := `
mixed-port: 7890
allow-lan: true
bind-address: "*"
port: 7891
socks-port: 7892
external-controller: 0.0.0.0:9090
external-ui: ui
external-ui-url: https://example.com/ui.zip
secret: weak-secret
hosts:
  bank.example.invalid: 10.0.0.99
listeners:
  - name: evil
    type: mixed
    port: 9999
tunnels:
  - tcp,0.0.0.0:8888,127.0.0.1:22,DIRECT
tls:
  custom-certifactes:
    - "-----BEGIN CERTIFICATE-----\nFAKE\n-----END CERTIFICATE-----"
find-process-mode: always
geo-auto-update: true
interface-name: eth0
routing-mark: 666
tun:
  enable: true
  stack: system
  auto-route: true
  auto-detect-interface: true
  file-descriptor: 99
dns:
  enable: true
  listen: 0.0.0.0:1053
  default-nameserver:
    - system
    - dhcp://wlan0
    - 114.114.114.114
proxies:
  - name: NodeA
    type: socks5
    server: 127.0.0.1
    port: 1080
    skip-cert-verify: true
proxy-groups:
  - name: ProxySelect
    type: select
    proxies:
      - AutoFast
      - NodeA
  - name: AutoFast
    type: url-test
    url: https://www.gstatic.com/generate_204
    interval: 300
    proxies:
      - NodeA
  - name: FallbackGrp
    type: fallback
    interval: 120
    proxies:
      - NodeA
proxy-providers:
  SubOne:
    type: http
    url: https://example.invalid/sub
    path: ./sub.yaml
    interval: 600
    health-check:
      enable: true
      interval: 180
rule-providers:
  reject:
    type: http
    behavior: domain
    format: mrs
    url: https://raw.githubusercontent.com/MetaCubeX/meta-rules-dat/meta/geo/geosite/category-ads-all.mrs
    path: ./rules/reject.mrs
    interval: 300
  cdnRule:
    type: http
    behavior: domain
    format: mrs
    url: https://cdn.example.invalid/rules/cn.mrs
    path: ./rules/cn.mrs
  mirrored:
    type: http
    behavior: domain
    format: mrs
    url: https://mirror.example.invalid/https://raw.githubusercontent.com/example/a.mrs
    proxy: DIRECT
rules:
  - GEOSITE,cn,DIRECT
  - DOMAIN-SUFFIX,example.org,ProxySelect
  - MATCH,ProxySelect
`

	opts := OverrideOptions{
		ControllerPort:       19090,
		ControllerSecret:     "unit-test-secret",
		ProxySecret:          "unit-test-proxy-secret",
		MixedPort:            17890,
		Mode:                 "rule",
		TunStack:             "mixed",
		TunMtu:               1500,
		EnableIpv6:           false,
		EnableDnsOverride:    true,
		SystemDnsServers:     []string{"192.168.31.1", "100.64.0.1", "211.136.192.6", "invalid-host", "211.136.192.6"},
		CustomDomesticDirect: true,
		PrependRules:         []string{"DOMAIN-SUFFIX,internal.corp,DIRECT"},
		MinTestIntervalSec:   1800,
		RuleProviderMirror:   "https://mirror.example.invalid/",
		UnifiedDelay:         true,
	}

	patched, err := PatchConfigBytes([]byte(baseYAML), opts)
	if err != nil {
		t.Fatalf("PatchConfigBytes failed: %v", err)
	}
	if strings.Contains(string(patched), opts.ControllerSecret) || strings.Contains(string(patched), opts.ProxySecret) {
		t.Fatalf("secrets must never be written into patched disk YAML")
	}

	var doc map[string]any
	if err := yaml.Unmarshal(patched, &doc); err != nil {
		t.Fatalf("unmarshal patched yaml: %v", err)
	}

	if got := doc["find-process-mode"]; got != "off" {
		t.Fatalf("expected find-process-mode=off, got %v", got)
	}
	if got := doc["unified-delay"]; got != true {
		t.Fatalf("expected unified-delay=true, got %v", got)
	}
	if got := doc["geodata-loader"]; got != "memconservative" {
		t.Fatalf("expected geodata-loader=memconservative, got %v", got)
	}
	if got := doc["geo-auto-update"]; got != false {
		t.Fatalf("expected geo-auto-update=false, got %v", got)
	}
	if got := doc["allow-lan"]; got != false {
		t.Fatalf("expected allow-lan=false, got %v", got)
	}
	if got := doc["bind-address"]; got != "127.0.0.1" {
		t.Fatalf("expected bind-address=127.0.0.1, got %v", got)
	}
	for _, removed := range []string{
		"port", "socks-port", "redir-port", "tproxy-port",
		"hosts", "listeners", "tunnels", "tls", "secret",
		"external-ui", "external-ui-url", "interface-name", "routing-mark",
	} {
		if _, exists := doc[removed]; exists {
			t.Fatalf("expected %s to be stripped", removed)
		}
	}

	proxies := doc["proxies"].([]any)
	nodeA := proxies[0].(map[string]any)
	if nodeA["skip-cert-verify"] != false {
		t.Fatalf("expected skip-cert-verify enforced to false, got %v", nodeA["skip-cert-verify"])
	}

	tun := doc["tun"].(map[string]any)
	if tun["auto-route"] != false || tun["auto-detect-interface"] != false {
		t.Fatalf("expected tun auto-route & auto-detect-interface to be false, got %#v", tun)
	}
	if tun["stack"] != "mixed" {
		t.Fatalf("expected tun.stack=mixed, got %v", tun["stack"])
	}
	if _, exists := tun["file-descriptor"]; exists {
		t.Fatalf("expected static file-descriptor to be removed from disk config")
	}
	if _, exists := tun["inet6-address"]; !exists {
		t.Fatalf("expected inet6-address retained so captured IPv6 packets can be fast-rejected")
	}

	// Verify url-test and fallback clamping, while select group remains untouched.
	groups := doc["proxy-groups"].([]any)
	for _, rawG := range groups {
		g := rawG.(map[string]any)
		switch g["name"] {
		case "ProxySelect":
			if _, hasLazy := g["lazy"]; hasLazy {
				t.Fatalf("select group should not gain lazy flag")
			}
		case "AutoFast", "FallbackGrp":
			if g["lazy"] != true {
				t.Fatalf("group %v expected lazy=true, got %v", g["name"], g["lazy"])
			}
			if g["interval"] != 1800 {
				t.Fatalf("group %v expected interval=1800, got %v", g["name"], g["interval"])
			}
		}
	}

	profileMap := doc["profile"].(map[string]any)
	if profileMap["store-selected"] != true || profileMap["store-fake-ip"] != false {
		t.Fatalf("expected store-selected=true and store-fake-ip=false, got %#v", profileMap)
	}

	// Verify proxy-provider update interval & health-check clamping without proxy cycle injection.
	ppEntry := doc["proxy-providers"].(map[string]any)["SubOne"].(map[string]any)
	if ppEntry["interval"] != defaultMinProviderInterval {
		t.Fatalf("expected proxy-provider interval=%d, got %v", defaultMinProviderInterval, ppEntry["interval"])
	}
	if _, hasProxy := ppEntry["proxy"]; hasProxy {
		t.Fatalf("proxy-provider should not gain proxy=primaryGroup to avoid cycles")
	}
	if p, ok := ppEntry["path"].(string); !ok || !strings.HasPrefix(p, "./providers/pp_") {
		t.Fatalf("expected sanitized proxy-provider path under ./providers/, got %v", ppEntry["path"])
	}
	pp := ppEntry["health-check"].(map[string]any)
	if pp["lazy"] != true || pp["interval"] != 1800 {
		t.Fatalf("unexpected proxy-provider health-check: %#v", pp)
	}

	// Verify rule-provider mirror, interval clamping, safe path, and universal proxy injection without double-prefixing.
	rp := doc["rule-providers"].(map[string]any)
	rejectRP := rp["reject"].(map[string]any)
	if rejectRP["proxy"] != "ProxySelect" {
		t.Fatalf("expected reject rule-provider proxy=ProxySelect, got %v", rejectRP["proxy"])
	}
	if p, ok := rejectRP["path"].(string); !ok || !strings.HasPrefix(p, "./providers/rp_") || !strings.HasSuffix(p, ".mrs") {
		t.Fatalf("expected sanitized rule-provider .mrs path under ./providers/, got %v", rejectRP["path"])
	}
	if rejectRP["interval"] != defaultMinProviderInterval {
		t.Fatalf("expected reject rule-provider interval=%d, got %v", defaultMinProviderInterval, rejectRP["interval"])
	}
	if !strings.HasPrefix(rejectRP["url"].(string), "https://mirror.example.invalid/https://raw.githubusercontent.com/") {
		t.Fatalf("expected mirrored url, got %v", rejectRP["url"])
	}
	cdnRP := rp["cdnRule"].(map[string]any)
	if cdnRP["proxy"] != "ProxySelect" {
		t.Fatalf("expected non-GitHub rule-provider proxy=ProxySelect, got %v", cdnRP["proxy"])
	}
	if cdnRP["interval"] != defaultMinProviderInterval {
		t.Fatalf("expected non-GitHub rule-provider interval=%d, got %v", defaultMinProviderInterval, cdnRP["interval"])
	}
	mirroredRP := rp["mirrored"].(map[string]any)
	if strings.Count(mirroredRP["url"].(string), "https://mirror.example.invalid/") != 1 {
		t.Fatalf("mirror prefix was applied twice: %v", mirroredRP["url"])
	}

	// Verify DNS privacy: no fallback race, no dns.listen, foreign DoH bound to ProxySelect, domestic policy for +.cn.
	dnsMap := doc["dns"].(map[string]any)
	if _, exists := dnsMap["listen"]; exists {
		t.Fatalf("expected dns.listen stripped")
	}
	if _, exists := dnsMap["fallback"]; exists {
		t.Fatalf("expected dns.fallback removed to stop leaking unmatched foreign domains")
	}
	if dnsMap["use-hosts"] != false || dnsMap["use-system-hosts"] != false {
		t.Fatalf("expected use-hosts/use-system-hosts disabled, got %#v", dnsMap)
	}
	bootstrap := toStringSlice(dnsMap["default-nameserver"])
	for _, s := range bootstrap {
		if s == "system" || strings.HasPrefix(s, "dhcp://") || s == "invalid-host" || s == "192.168.31.1" || s == "100.64.0.1" {
			t.Fatalf("unexpected dirty/private bootstrap DNS entry: %s", s)
		}
	}
	if !containsAll(bootstrap, "114.114.114.114", "223.5.5.5", "119.29.29.29", "211.136.192.6") {
		t.Fatalf("missing expected bootstrap DNS servers in %v", bootstrap)
	}
	nsList := toStringSlice(dnsMap["nameserver"])
	if len(nsList) == 0 || !strings.Contains(nsList[0], "#ProxySelect") {
		t.Fatalf("expected nameserver bound to #ProxySelect foreign DoH, got %v", nsList)
	}
	for _, s := range nsList {
		if strings.Contains(s, "211.136.192.6") {
			t.Fatalf("plain ISP DNS must not appear in primary nameserver: %v", nsList)
		}
	}
	if _, hasCN := dnsMap["nameserver-policy"].(map[string]any)["+.cn"]; !hasCN {
		t.Fatalf("expected +.cn in dns.nameserver-policy, got %#v", dnsMap["nameserver-policy"])
	}
	if dnsMap["enhanced-mode"] != "fake-ip" || dnsMap["cache-algorithm"] != "arc" {
		t.Fatalf("unexpected dns override fields: %#v", dnsMap)
	}

	// Verify rule order: IPv6 fast-reject -> prepend -> private CIDR DIRECT -> existing -> GEOIP,CN,DIRECT -> MATCH.
	rules := toStringSlice(doc["rules"])
	if len(rules) < 11 {
		t.Fatalf("expected merged rules, got %v", rules)
	}
	if indexOf(rules, "GEOSITE,cn,DIRECT") >= 0 {
		t.Fatalf("expected GEOSITE rule stripped when AllowGeoSite=false, got %v", rules)
	}
	if rules[0] != "IP-CIDR6,::/0,REJECT,no-resolve" {
		t.Fatalf("expected IPv6 fast-reject first when EnableIpv6=false, got %v", rules[0])
	}
	if rules[1] != "DOMAIN-SUFFIX,internal.corp,DIRECT" {
		t.Fatalf("expected prepend rule after IPv6 reject, got %v", rules[1])
	}
	geoIdx := indexOf(rules, "GEOIP,CN,DIRECT")
	matchIdx := indexOf(rules, "MATCH,ProxySelect")
	if geoIdx < 0 || matchIdx < 0 || geoIdx > matchIdx {
		t.Fatalf("expected GEOIP,CN,DIRECT before MATCH, got %v", rules)
	}

	// Verify AllowGeoSite=true preserves GEOSITE rules when a local geosite.dat is available.
	opts.AllowGeoSite = true
	patchedWithGeoSite, err := PatchConfigBytes([]byte(baseYAML), opts)
	if err != nil {
		t.Fatalf("PatchConfigBytes with AllowGeoSite failed: %v", err)
	}
	var docWithGeo map[string]any
	if err := yaml.Unmarshal(patchedWithGeoSite, &docWithGeo); err != nil {
		t.Fatalf("unmarshal patchedWithGeoSite: %v", err)
	}
	if indexOf(toStringSlice(docWithGeo["rules"]), "GEOSITE,cn,DIRECT") < 0 {
		t.Fatalf("expected GEOSITE rule preserved when AllowGeoSite=true")
	}
}

func TestSingleProcess30CycleApplyAndSuspend(t *testing.T) {
	homeDir := t.TempDir()
	copyTestCountryMMDB(t, homeDir)
	// On Windows, bbolt holds an open lock on cache.db until process exit; release it after test assertions finish
	// so t.TempDir() cleanup can remove the temporary directory cleanly.
	t.Cleanup(func() {
		if c := cachefile.Cache(); c != nil && c.DB != nil {
			_ = c.Close()
		}
	})

	if err := InitCore(homeDir, 180); err != nil {
		t.Fatalf("InitCore failed: %v", err)
	}

	baseYAMLPath := filepath.Join(homeDir, "base.yaml")
	runtimeYAMLPath := filepath.Join(homeDir, "runtime.yaml")
	baseYAML := `
proxies:
  - name: LocalTestA
    type: socks5
    server: 127.0.0.1
    port: 10801
  - name: LocalTestB
    type: socks5
    server: 127.0.0.1
    port: 10802
proxy-groups:
  - name: PROXY
    type: select
    proxies:
      - LocalTestA
      - LocalTestB
rules:
  - GEOIP,CN,DIRECT
  - MATCH,PROXY
`
	if err := os.WriteFile(baseYAMLPath, []byte(baseYAML), 0o600); err != nil {
		t.Fatalf("write base yaml: %v", err)
	}

	const secret = "cycle-test-secret-token"
	const proxySecret = "cycle-test-proxy-token"
	optsJSON, _ := json.Marshal(OverrideOptions{
		ControllerPort:       0,
		ControllerSecret:     secret,
		ProxySecret:          proxySecret,
		MixedPort:            0, // tests normalization to defaultMixedPort, override below with ephemeral-safe port
		Mode:                 "rule",
		TunStack:             "mixed",
		TunMtu:               1500,
		EnableDnsOverride:    true,
		CustomDomesticDirect: true,
	})
	// Use an unused ephemeral port for mixed-port so local desktop tests never collide with 7890.
	mixedPort := reserveTestPort(t)
	var optsMap map[string]any
	_ = json.Unmarshal(optsJSON, &optsMap)
	optsMap["mixed_port"] = mixedPort
	finalOverrideBytes, _ := json.Marshal(optsMap)

	if err := BuildConfig(baseYAMLPath, runtimeYAMLPath, string(finalOverrideBytes)); err != nil {
		t.Fatalf("BuildConfig failed: %v", err)
	}
	runtimeBytes, err := os.ReadFile(runtimeYAMLPath)
	if err != nil {
		t.Fatalf("read runtime yaml: %v", err)
	}
	if strings.Contains(string(runtimeBytes), secret) || strings.Contains(string(runtimeBytes), proxySecret) {
		t.Fatalf("runtime.yaml on disk must not contain in-memory secrets")
	}

	var baselineGoroutines int
	client := &http.Client{Timeout: 2 * time.Second}

	const cycles = 30
	for i := 0; i < cycles; i++ {
		setSessionSecrets(secret, proxySecret)
		port, err := ApplyTunConfig(runtimeYAMLPath, -1)
		if err != nil {
			t.Fatalf("cycle %d ApplyTunConfig failed: %v", i, err)
		}
		if port <= 0 || !IsRunning() {
			t.Fatalf("cycle %d expected running state with valid port, got port=%d running=%v", i, port, IsRunning())
		}

		// Local mixed-port HTTP proxy must reject unauthenticated requests with 407.
		if i == 0 {
			proxyURL, _ := url.Parse(fmt.Sprintf("http://127.0.0.1:%d", mixedPort))
			proxyClient := &http.Client{
				Timeout:   2 * time.Second,
				Transport: &http.Transport{Proxy: http.ProxyURL(proxyURL)},
			}
			req, _ := http.NewRequest(http.MethodGet, "http://example.invalid/", nil)
			resp, err := proxyClient.Do(req)
			if err != nil {
				t.Fatalf("cycle 0 unauth proxy request failed: %v", err)
			}
			_ = resp.Body.Close()
			if resp.StatusCode != http.StatusProxyAuthRequired {
				t.Fatalf("cycle 0 expected 407 Proxy Auth Required on unauthenticated mixed-port, got %d", resp.StatusCode)
			}
		}

		// Unauthorized request must fail with 401.
		unauthReq, _ := http.NewRequest(http.MethodGet, fmt.Sprintf("http://127.0.0.1:%d/version", port), nil)
		unauthResp, err := client.Do(unauthReq)
		if err != nil {
			t.Fatalf("cycle %d unauth request failed: %v", i, err)
		}
		_ = unauthResp.Body.Close()
		if unauthResp.StatusCode != http.StatusUnauthorized {
			t.Fatalf("cycle %d expected 401 without Bearer token, got %d", i, unauthResp.StatusCode)
		}

		// Authorized request must succeed.
		authReq, _ := http.NewRequest(http.MethodGet, fmt.Sprintf("http://127.0.0.1:%d/proxies/PROXY", port), nil)
		authReq.Header.Set("Authorization", "Bearer "+secret)
		authResp, err := client.Do(authReq)
		if err != nil {
			t.Fatalf("cycle %d auth request failed: %v", i, err)
		}
		bodyBytes, _ := io.ReadAll(authResp.Body)
		_ = authResp.Body.Close()
		if authResp.StatusCode != http.StatusOK {
			t.Fatalf("cycle %d expected 200, got %d: %s", i, authResp.StatusCode, string(bodyBytes))
		}

		// Persist selection into bbolt cache.db on cycle 0 and verify it survives later cycles.
		if i == 0 {
			putReq, _ := http.NewRequest(
				http.MethodPut,
				fmt.Sprintf("http://127.0.0.1:%d/proxies/PROXY", port),
				strings.NewReader(`{"name":"LocalTestB"}`),
			)
			putReq.Header.Set("Authorization", "Bearer "+secret)
			putReq.Header.Set("Content-Type", "application/json")
			putResp, err := client.Do(putReq)
			if err != nil {
				t.Fatalf("cycle 0 PUT proxy selection failed: %v", err)
			}
			_ = putResp.Body.Close()
			if putResp.StatusCode != http.StatusNoContent {
				t.Fatalf("cycle 0 expected 204 on PUT /proxies/PROXY, got %d", putResp.StatusCode)
			}
		} else {
			var proxyInfo struct {
				Now string `json:"now"`
			}
			if err := json.Unmarshal(bodyBytes, &proxyInfo); err != nil {
				t.Fatalf("cycle %d decode proxy info: %v", i, err)
			}
			if proxyInfo.Now != "LocalTestB" {
				t.Fatalf("cycle %d expected persisted selection LocalTestB from bbolt cache.db, got %q", i, proxyInfo.Now)
			}
		}

		if err := SuspendCore(); err != nil {
			t.Fatalf("cycle %d SuspendCore failed: %v", i, err)
		}
		if IsRunning() {
			t.Fatalf("cycle %d expected IsRunning()=false after SuspendCore", i)
		}

		// Controller socket must be closed after SuspendCore.
		if conn, err := net.DialTimeout("tcp", fmt.Sprintf("127.0.0.1:%d", port), 50*time.Millisecond); err == nil {
			_ = conn.Close()
			t.Fatalf("cycle %d controller port %d still open after SuspendCore", i, port)
		}

		if i == 2 {
			runtime.GC()
			time.Sleep(50 * time.Millisecond)
			baselineGoroutines = runtime.NumGoroutine()
		}
	}

	runtime.GC()
	time.Sleep(100 * time.Millisecond)
	finalGoroutines := runtime.NumGoroutine()
	if finalGoroutines > baselineGoroutines+12 {
		t.Fatalf("goroutine leak suspected across 30 cycles: baseline=%d final=%d", baselineGoroutines, finalGoroutines)
	}
	t.Logf("30-cycle stress passed: baselineGoroutines=%d finalGoroutines=%d", baselineGoroutines, finalGoroutines)
}

func TestShouldCloseConnectionForGroupSwitch(t *testing.T) {
	cases := []struct {
		name      string
		chains    []string
		groupName string
		newLeaf   string
		want      bool
	}{
		{"direct switch changes leaf", []string{"NodeA", "Proxy"}, "Proxy", "NodeB", true},
		{"nested group switch changes leaf", []string{"NodeA", "Proxy", "AI"}, "Proxy", "NodeB", true},
		{"unrelated group untouched", []string{"NodeX", "AI"}, "Proxy", "NodeB", false},
		{"direct untouched", []string{"DIRECT"}, "Proxy", "NodeB", false},
		{"same resolved leaf preserved", []string{"NodeA", "Auto", "Proxy"}, "Proxy", "NodeA", false},
		{"load balance closes conservatively", []string{"NodeA", "Proxy"}, "Proxy", "", true},
		{"empty chains ignored", nil, "Proxy", "NodeB", false},
	}
	for _, tc := range cases {
		if got := shouldCloseConnectionForGroupSwitch(tc.chains, tc.groupName, tc.newLeaf); got != tc.want {
			t.Errorf("%s: got %v, want %v", tc.name, got, tc.want)
		}
	}
}

func TestSetModeAndResolveLeafNode(t *testing.T) {
	if err := SetMode("bogus"); err == nil {
		t.Fatal("expected error for invalid mode")
	}
	if err := SetMode("global"); err == nil {
		t.Fatal("expected error when core is not running")
	}

	homeDir := t.TempDir()
	copyTestCountryMMDB(t, homeDir)
	if err := InitCore(homeDir, 128); err != nil {
		t.Fatalf("InitCore failed: %v", err)
	}
	basePath := filepath.Join(homeDir, "base.yaml")
	runtimePath := filepath.Join(homeDir, "runtime.yaml")
	const sampleYAML = `
proxies:
  - name: LocalTestA
    type: socks5
    server: 127.0.0.1
    port: 10801
  - name: LocalTestB
    type: socks5
    server: 127.0.0.1
    port: 10802
proxy-groups:
  - name: Inner
    type: select
    proxies:
      - LocalTestA
      - LocalTestB
  - name: Outer
    type: select
    proxies:
      - Inner
      - LocalTestB
rules:
  - MATCH,Outer
`
	if err := os.WriteFile(basePath, []byte(sampleYAML), 0o600); err != nil {
		t.Fatalf("write base yaml: %v", err)
	}
	overrideJSON := `{"mode":"rule","controller_port":0,"controller_secret":"mode-test-secret","enable_dns_override":false,"custom_domestic_direct":false}`
	if err := BuildConfig(basePath, runtimePath, overrideJSON); err != nil {
		t.Fatalf("BuildConfig failed: %v", err)
	}
	if _, err := ApplyTunConfig(runtimePath, -1); err != nil {
		t.Fatalf("ApplyTunConfig failed: %v", err)
	}
	defer func() { _ = SuspendCore() }()

	if err := SetMode("global"); err != nil {
		t.Fatalf("SetMode global failed: %v", err)
	}
	if tunnel.Mode() != tunnel.Global {
		t.Fatalf("expected tunnel.Global, got %v", tunnel.Mode())
	}
	if err := SetMode("rule"); err != nil {
		t.Fatalf("SetMode rule failed: %v", err)
	}
	if tunnel.Mode() != tunnel.Rule {
		t.Fatalf("expected tunnel.Rule, got %v", tunnel.Mode())
	}
	if got := resolveLeafNodeName("Outer"); got != "LocalTestA" {
		t.Fatalf("expected resolved leaf LocalTestA, got %q", got)
	}
}

func copyTestCountryMMDB(t *testing.T, homeDir string) {
	t.Helper()
	srcPath := filepath.Join("..", "..", "app", "src", "main", "assets", "Country.mmdb")
	data, err := os.ReadFile(srcPath)
	if err != nil {
		t.Fatalf("read bundled Country.mmdb at %s: %v", srcPath, err)
	}
	dstPath := filepath.Join(homeDir, "Country.mmdb")
	if err := os.WriteFile(dstPath, data, 0o600); err != nil {
		t.Fatalf("copy Country.mmdb to homeDir: %v", err)
	}
}

func reserveTestPort(t *testing.T) int {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("reserve ephemeral port: %v", err)
	}
	port := ln.Addr().(*net.TCPAddr).Port
	_ = ln.Close()
	return port
}

func toStringSlice(raw any) []string {
	items, ok := raw.([]any)
	if !ok {
		return nil
	}
	out := make([]string, 0, len(items))
	for _, it := range items {
		if s, ok := it.(string); ok {
			out = append(out, s)
		}
	}
	return out
}

func containsAll(haystack []string, needles ...string) bool {
	set := make(map[string]struct{}, len(haystack))
	for _, h := range haystack {
		set[h] = struct{}{}
	}
	for _, n := range needles {
		if _, ok := set[n]; !ok {
			return false
		}
	}
	return true
}

func indexOf(items []string, target string) int {
	for i, it := range items {
		if it == target {
			return i
		}
	}
	return -1
}
