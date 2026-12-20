package neoclashcore

import (
	"bytes"
	"encoding/json"
	"fmt"
	"net/netip"
	"net/url"
	"strconv"
	"strings"

	"go.yaml.in/yaml/v3"
)

const (
	defaultMixedPort           = 7890
	defaultTunStack            = "gvisor"
	defaultTunMTU              = 1500
	defaultMinTestInterval     = 1800
	defaultMinProviderInterval = 86400
	defaultTunInet4Address     = "198.18.0.1/30"
	defaultTunInet6Address     = "fdfe:dcba:9876::1/126"
	defaultFakeIPRange         = "198.18.0.1/16"
	primaryDomesticDNS         = "223.5.5.5"
	secondaryDomesticDNS       = "119.29.29.29"
	primaryDomesticDoH         = "https://dns.alidns.com/dns-query"
	secondaryDomesticDoH       = "https://doh.pub/dns-query"
	primaryForeignDoH          = "https://cloudflare-dns.com/dns-query"
	secondaryForeignDoH        = "https://dns.google/dns-query"
)

var (
	cgnatPrefix     = netip.MustParsePrefix("100.64.0.0/10")
	benchmarkPrefix = netip.MustParsePrefix("198.18.0.0/15")
)

// OverrideOptions mirrors Kotlin DataStore structured overrides serialized as JSON.
type OverrideOptions struct {
	ControllerPort       int      `json:"controller_port"`
	ControllerSecret     string   `json:"controller_secret"`
	MixedPort            int      `json:"mixed_port"`
	Mode                 string   `json:"mode"`
	TunStack             string   `json:"tun_stack"`
	TunMtu               int      `json:"tun_mtu"`
	EnableIpv6           bool     `json:"enable_ipv6"`
	EnableDnsOverride    bool     `json:"enable_dns_override"`
	SystemDnsServers     []string `json:"system_dns_servers"`
	CustomDomesticDirect bool     `json:"custom_domestic_direct"`
	PrependRules         []string `json:"prepend_rules"`
	MinTestIntervalSec   int      `json:"min_test_interval_sec"`
	RuleProviderMirror   string   `json:"rule_provider_mirror"`
	UnifiedDelay         bool     `json:"unified_delay"`
	AllowGeoSite         bool     `json:"allow_geosite,omitempty"`
}

func (o OverrideOptions) normalized() OverrideOptions {
	if o.MixedPort <= 0 {
		o.MixedPort = defaultMixedPort
	}
	switch strings.ToLower(strings.TrimSpace(o.Mode)) {
	case "global", "direct", "rule":
		o.Mode = strings.ToLower(strings.TrimSpace(o.Mode))
	default:
		o.Mode = "rule"
	}
	switch strings.ToLower(strings.TrimSpace(o.TunStack)) {
	case "system", "gvisor", "mixed", "mips":
		o.TunStack = strings.ToLower(strings.TrimSpace(o.TunStack))
	default:
		o.TunStack = defaultTunStack
	}
	if o.TunMtu < 1280 {
		o.TunMtu = defaultTunMTU
	}
	if o.MinTestIntervalSec <= 0 {
		o.MinTestIntervalSec = defaultMinTestInterval
	}
	o.RuleProviderMirror = strings.TrimSpace(o.RuleProviderMirror)
	if o.RuleProviderMirror != "" && !strings.HasSuffix(o.RuleProviderMirror, "/") {
		o.RuleProviderMirror += "/"
	}
	return o
}

// ParseOverrideOptions decodes JSON override settings, returning normalized defaults if empty.
func ParseOverrideOptions(rawJSON string) (OverrideOptions, error) {
	var opts OverrideOptions
	trimmed := strings.TrimSpace(rawJSON)
	if trimmed != "" {
		if err := json.Unmarshal([]byte(trimmed), &opts); err != nil {
			return opts, fmt.Errorf("invalid override json: %w", err)
		}
	}
	return opts.normalized(), nil
}

// PatchConfigBytes applies the 4-stage pure AST override pipeline without discarding unknown proxy fields.
func PatchConfigBytes(baseYAML []byte, opts OverrideOptions) ([]byte, error) {
	opts = opts.normalized()
	root, err := parseRootMapping(baseYAML)
	if err != nil {
		return nil, err
	}

	enforceCoreRuntime(root, opts)
	enforceBatteryAndProviders(root, opts)
	applyDnsOverride(root, opts)
	applyCustomRules(root, opts)

	var out bytes.Buffer
	enc := yaml.NewEncoder(&out)
	enc.SetIndent(2)
	if err := enc.Encode(root); err != nil {
		return nil, fmt.Errorf("encode patched yaml: %w", err)
	}
	if err := enc.Close(); err != nil {
		return nil, fmt.Errorf("finalize patched yaml: %w", err)
	}
	return out.Bytes(), nil
}

func parseRootMapping(raw []byte) (*yaml.Node, error) {
	if len(bytes.TrimSpace(raw)) == 0 {
		return &yaml.Node{
			Kind: yaml.DocumentNode,
			Content: []*yaml.Node{
				{Kind: yaml.MappingNode, Tag: "!!map"},
			},
		}, nil
	}

	var doc yaml.Node
	if err := yaml.Unmarshal(raw, &doc); err != nil {
		return nil, fmt.Errorf("parse base yaml: %w", err)
	}
	if doc.Kind != yaml.DocumentNode || len(doc.Content) == 0 {
		return nil, fmt.Errorf("invalid yaml document structure")
	}
	if doc.Content[0].Kind != yaml.MappingNode {
		return nil, fmt.Errorf("root yaml node must be a mapping")
	}
	return &doc, nil
}

func rootMap(doc *yaml.Node) *yaml.Node {
	return doc.Content[0]
}

func enforceCoreRuntime(doc *yaml.Node, opts OverrideOptions) {
	root := rootMap(doc)

	setMapInt(root, "mixed-port", opts.MixedPort)
	setMapStr(root, "mode", opts.Mode)
	setMapBool(root, "ipv6", opts.EnableIpv6)
	setMapBool(root, "unified-delay", opts.UnifiedDelay)
	setMapStr(root, "find-process-mode", "off")
	setMapStr(root, "geodata-loader", "memconservative")
	setMapBool(root, "geo-auto-update", false)

	// Strip desktop/UI controller assets and Linux-only marks that conflict with Android VpnService.
	for _, key := range []string{
		"external-controller",
		"external-controller-tls",
		"external-controller-unix",
		"external-controller-pipe",
		"secret",
		"external-ui",
		"external-ui-url",
		"external-ui-name",
		"ebpf",
		"routing-mark",
		"interface-name",
	} {
		deleteMapKey(root, key)
	}
	if opts.ControllerPort > 0 {
		setMapStr(root, "external-controller", fmt.Sprintf("127.0.0.1:%d", opts.ControllerPort))
	}
	if opts.ControllerSecret != "" {
		setMapStr(root, "secret", opts.ControllerSecret)
	}

	profileNode := ensureMapping(root, "profile")
	setMapBool(profileNode, "store-selected", true)
	// Node switching via PUT /proxies leaves the in-memory Fake-IP pool intact; disabling
	// persistence avoids bbolt flash writes on every newly resolved domain during daily browsing.
	setMapBool(profileNode, "store-fake-ip", false)

	tunNode := ensureMapping(root, "tun")
	setMapBool(tunNode, "enable", true)
	setMapStr(tunNode, "stack", opts.TunStack)
	setMapInt(tunNode, "mtu", opts.TunMtu)
	// Android 11+ SELinux blocks netlink RTM_GETLINK; VpnService manages routes directly.
	setMapBool(tunNode, "auto-route", false)
	setMapBool(tunNode, "auto-detect-interface", false)
	setMapSeqStr(tunNode, "dns-hijack", []string{"any:53", "tcp://any:53"})
	setMapSeqStr(tunNode, "inet4-address", []string{defaultTunInet4Address})
	if opts.EnableIpv6 {
		setMapSeqStr(tunNode, "inet6-address", []string{defaultTunInet6Address})
	} else {
		deleteMapKey(tunNode, "inet6-address")
	}
	// Never persist stale TUN descriptor integers to disk; ApplyTunConfig injects the live dup'd FD in memory.
	deleteMapKey(tunNode, "file-descriptor")
	deleteMapKey(tunNode, "device")
}

func enforceBatteryAndProviders(doc *yaml.Node, opts OverrideOptions) {
	root := rootMap(doc)
	primaryGroup := ""

	if groupsNode := getMapValue(root, "proxy-groups"); groupsNode != nil && groupsNode.Kind == yaml.SequenceNode {
		for _, g := range groupsNode.Content {
			if g.Kind != yaml.MappingNode {
				continue
			}
			gName := getMapScalar(g, "name")
			gType := strings.ToLower(getMapScalar(g, "type"))
			if primaryGroup == "" && gName != "" && gType == "select" {
				primaryGroup = gName
			}
			if gType == "url-test" || gType == "fallback" || gType == "load-balance" {
				setMapBool(g, "lazy", true)
				clampMinInterval(g, opts.MinTestIntervalSec)
			}
		}
		if primaryGroup == "" && len(groupsNode.Content) > 0 {
			primaryGroup = getMapScalar(groupsNode.Content[0], "name")
		}
	}

	if ppNode := getMapValue(root, "proxy-providers"); ppNode != nil && ppNode.Kind == yaml.MappingNode {
		for i := 1; i < len(ppNode.Content); i += 2 {
			provider := ppNode.Content[i]
			if provider.Kind != yaml.MappingNode {
				continue
			}
			if strings.EqualFold(getMapScalar(provider, "type"), "http") {
				clampMinInterval(provider, defaultMinProviderInterval)
				rawURL := getMapScalar(provider, "url")
				if isGitHubURL(rawURL) && opts.RuleProviderMirror != "" && !strings.HasPrefix(rawURL, opts.RuleProviderMirror) {
					setMapStr(provider, "url", opts.RuleProviderMirror+rawURL)
				}
				// Do not inject proxy=primaryGroup into proxy-providers to avoid cyclic group references.
			}
			hc := getMapValue(provider, "health-check")
			if hc == nil || hc.Kind != yaml.MappingNode {
				continue
			}
			if strings.EqualFold(getMapScalar(hc, "enable"), "false") {
				continue
			}
			setMapBool(hc, "lazy", true)
			clampMinInterval(hc, opts.MinTestIntervalSec)
		}
	}

	if rpNode := getMapValue(root, "rule-providers"); rpNode != nil && rpNode.Kind == yaml.MappingNode {
		for i := 1; i < len(rpNode.Content); i += 2 {
			provider := rpNode.Content[i]
			if provider.Kind != yaml.MappingNode {
				continue
			}
			if !strings.EqualFold(getMapScalar(provider, "type"), "http") {
				continue
			}
			clampMinInterval(provider, defaultMinProviderInterval)
			rawURL := getMapScalar(provider, "url")
			if isGitHubURL(rawURL) && opts.RuleProviderMirror != "" && !strings.HasPrefix(rawURL, opts.RuleProviderMirror) {
				setMapStr(provider, "url", opts.RuleProviderMirror+rawURL)
			}
			// App UID is excluded from TUN, so Go fetches every remote rule-provider DIRECT unless bound to a proxy group.
			if getMapScalar(provider, "proxy") == "" && primaryGroup != "" {
				setMapStr(provider, "proxy", primaryGroup)
			}
		}
	}
}

func applyDnsOverride(doc *yaml.Node, opts OverrideOptions) {
	root := rootMap(doc)
	dnsNode := ensureMapping(root, "dns")
	// Only append public system DNS IPs so LAN gateway addresses captured on Wi-Fi never stall on 5G.
	validSystemDNS := filterPublicIPs(opts.SystemDnsServers)

	existingBootstrap := getMapSeqStr(dnsNode, "default-nameserver")
	cleanBootstrap := filterValidIPs(existingBootstrap)
	cleanBootstrap = appendUniqueStr(cleanBootstrap, primaryDomesticDNS, secondaryDomesticDNS)
	cleanBootstrap = appendUniqueStr(cleanBootstrap, validSystemDNS...)
	setMapSeqStr(dnsNode, "default-nameserver", cleanBootstrap)

	if !opts.EnableDnsOverride {
		return
	}

	setMapBool(dnsNode, "enable", true)
	setMapBool(dnsNode, "ipv6", opts.EnableIpv6)
	setMapStr(dnsNode, "enhanced-mode", "fake-ip")
	setMapStr(dnsNode, "fake-ip-range", defaultFakeIPRange)
	setMapStr(dnsNode, "cache-algorithm", "arc")
	setMapBool(dnsNode, "respect-rules", true)

	domesticServers := appendUniqueStr(
		[]string{primaryDomesticDoH, secondaryDomesticDoH},
		validSystemDNS...,
	)
	setMapSeqStr(dnsNode, "nameserver", domesticServers)
	setMapSeqStr(dnsNode, "proxy-server-nameserver", []string{primaryDomesticDoH, secondaryDomesticDoH})
	setMapSeqStr(dnsNode, "direct-nameserver", domesticServers)
	setMapSeqStr(dnsNode, "fallback", []string{primaryForeignDoH, secondaryForeignDoH})

	fakeIPFilters := []string{
		"*.lan",
		"*.local",
		"router.*",
		"localhost.ptlogin2.qq.com",
		"+.msftconnecttest.com",
		"+.msftncsi.com",
		"connectivitycheck.gstatic.com",
		"captive.apple.com",
		"time.*.com",
		"time.*.gov",
		"time.*.edu.cn",
		"ntp.*.com",
		"+.pool.ntp.org",
		"+.stun.*.*",
		"+.stun.*.*.*",
		"+.stun.*.*.*.*",
	}
	setMapSeqStr(dnsNode, "fake-ip-filter", fakeIPFilters)

	fallbackFilter := ensureMapping(dnsNode, "fallback-filter")
	setMapBool(fallbackFilter, "geoip", true)
	setMapStr(fallbackFilter, "geoip-code", "CN")
	setMapSeqStr(fallbackFilter, "ipcidr", []string{"240.0.0.0/4", "0.0.0.0/32"})
}

func applyCustomRules(doc *yaml.Node, opts OverrideOptions) {
	root := rootMap(doc)
	existing := getMapSeqStr(root, "rules")

	var prefix []string
	for _, r := range opts.PrependRules {
		trimmed := strings.TrimSpace(r)
		if trimmed != "" {
			prefix = append(prefix, trimmed)
		}
	}

	if opts.CustomDomesticDirect {
		privateCIDRs := []string{
			"IP-CIDR,127.0.0.0/8,DIRECT,no-resolve",
			"IP-CIDR,10.0.0.0/8,DIRECT,no-resolve",
			"IP-CIDR,172.16.0.0/12,DIRECT,no-resolve",
			"IP-CIDR,192.168.0.0/16,DIRECT,no-resolve",
			"IP-CIDR,100.64.0.0/10,DIRECT,no-resolve",
			"IP-CIDR6,fc00::/7,DIRECT,no-resolve",
			"IP-CIDR6,fe80::/10,DIRECT,no-resolve",
		}
		prefix = append(prefix, privateCIDRs...)
	}

	merged := make([]string, 0, len(prefix)+len(existing)+1)
	seen := make(map[string]struct{}, len(prefix)+len(existing)+1)
	for _, r := range prefix {
		if shouldStripGeoSite(r, opts.AllowGeoSite) {
			continue
		}
		if _, ok := seen[r]; !ok {
			seen[r] = struct{}{}
			merged = append(merged, r)
		}
	}

	hasGeoIPCN := false
	for _, r := range existing {
		if strings.HasPrefix(strings.ToUpper(strings.TrimSpace(r)), "GEOIP,CN,") {
			hasGeoIPCN = true
			break
		}
	}

	geoInserted := false
	for _, r := range existing {
		trimmed := strings.TrimSpace(r)
		if trimmed == "" || shouldStripGeoSite(trimmed, opts.AllowGeoSite) {
			continue
		}
		if opts.CustomDomesticDirect && !hasGeoIPCN && !geoInserted && strings.HasPrefix(strings.ToUpper(trimmed), "MATCH,") {
			const cnDirect = "GEOIP,CN,DIRECT"
			if _, ok := seen[cnDirect]; !ok {
				seen[cnDirect] = struct{}{}
				merged = append(merged, cnDirect)
			}
			geoInserted = true
		}
		if _, ok := seen[trimmed]; !ok {
			seen[trimmed] = struct{}{}
			merged = append(merged, trimmed)
		}
	}

	if opts.CustomDomesticDirect && !hasGeoIPCN && !geoInserted {
		const cnDirect = "GEOIP,CN,DIRECT"
		if _, ok := seen[cnDirect]; !ok {
			merged = append(merged, cnDirect)
		}
	}

	setMapSeqStr(root, "rules", merged)
}

func clampMinInterval(m *yaml.Node, minSec int) {
	raw := getMapScalar(m, "interval")
	if raw == "" {
		setMapInt(m, "interval", minSec)
		return
	}
	val, err := strconv.Atoi(raw)
	if err != nil || val < minSec {
		setMapInt(m, "interval", minSec)
	}
}

func isGitHubURL(rawURL string) bool {
	u, err := url.Parse(strings.TrimSpace(rawURL))
	if err != nil {
		return false
	}
	host := strings.ToLower(u.Hostname())
	return host == "github.com" || host == "raw.githubusercontent.com" || host == "gist.githubusercontent.com"
}

// Strip GEOSITE rules when no local geosite.dat exists to prevent mihomo from blocking startup on a GitHub download over 5G.
func shouldStripGeoSite(rule string, allowGeoSite bool) bool {
	if allowGeoSite {
		return false
	}
	return strings.HasPrefix(strings.ToUpper(strings.TrimSpace(rule)), "GEOSITE,")
}

func filterValidIPs(items []string) []string {
	var out []string
	seen := make(map[string]struct{}, len(items))
	for _, item := range items {
		candidate := strings.TrimSpace(item)
		if candidate == "" {
			continue
		}
		addr, err := netip.ParseAddr(candidate)
		if err != nil {
			continue
		}
		canonical := addr.Unmap().String()
		if _, ok := seen[canonical]; !ok {
			seen[canonical] = struct{}{}
			out = append(out, canonical)
		}
	}
	return out
}

func filterPublicIPs(items []string) []string {
	var out []string
	seen := make(map[string]struct{}, len(items))
	for _, item := range items {
		candidate := strings.TrimSpace(item)
		if candidate == "" {
			continue
		}
		addr, err := netip.ParseAddr(candidate)
		if err != nil {
			continue
		}
		unmapped := addr.Unmap()
		if unmapped.IsPrivate() ||
			unmapped.IsLoopback() ||
			unmapped.IsLinkLocalUnicast() ||
			unmapped.IsLinkLocalMulticast() ||
			unmapped.IsMulticast() ||
			unmapped.IsUnspecified() ||
			cgnatPrefix.Contains(unmapped) ||
			benchmarkPrefix.Contains(unmapped) {
			continue
		}
		canonical := unmapped.String()
		if _, ok := seen[canonical]; !ok {
			seen[canonical] = struct{}{}
			out = append(out, canonical)
		}
	}
	return out
}

func appendUniqueStr(base []string, extra ...string) []string {
	seen := make(map[string]struct{}, len(base)+len(extra))
	out := make([]string, 0, len(base)+len(extra))
	for _, s := range base {
		if _, ok := seen[s]; !ok {
			seen[s] = struct{}{}
			out = append(out, s)
		}
	}
	for _, s := range extra {
		if s == "" {
			continue
		}
		if _, ok := seen[s]; !ok {
			seen[s] = struct{}{}
			out = append(out, s)
		}
	}
	return out
}

func getMapValue(m *yaml.Node, key string) *yaml.Node {
	if m == nil || m.Kind != yaml.MappingNode {
		return nil
	}
	for i := 0; i+1 < len(m.Content); i += 2 {
		if m.Content[i].Value == key {
			return m.Content[i+1]
		}
	}
	return nil
}

func getMapScalar(m *yaml.Node, key string) string {
	val := getMapValue(m, key)
	if val == nil || val.Kind != yaml.ScalarNode {
		return ""
	}
	return val.Value
}

func getMapSeqStr(m *yaml.Node, key string) []string {
	seq := getMapValue(m, key)
	if seq == nil || seq.Kind != yaml.SequenceNode {
		return nil
	}
	out := make([]string, 0, len(seq.Content))
	for _, item := range seq.Content {
		if item.Kind == yaml.ScalarNode {
			out = append(out, item.Value)
		}
	}
	return out
}

func ensureMapping(m *yaml.Node, key string) *yaml.Node {
	existing := getMapValue(m, key)
	if existing != nil && existing.Kind == yaml.MappingNode {
		return existing
	}
	node := &yaml.Node{Kind: yaml.MappingNode, Tag: "!!map"}
	setMapNode(m, key, node)
	return node
}

func setMapStr(m *yaml.Node, key, val string) {
	setMapNode(m, key, &yaml.Node{Kind: yaml.ScalarNode, Tag: "!!str", Value: val})
}

func setMapInt(m *yaml.Node, key string, val int) {
	setMapNode(m, key, &yaml.Node{Kind: yaml.ScalarNode, Tag: "!!int", Value: strconv.Itoa(val)})
}

func setMapBool(m *yaml.Node, key string, val bool) {
	setMapNode(m, key, &yaml.Node{Kind: yaml.ScalarNode, Tag: "!!bool", Value: strconv.FormatBool(val)})
}

func setMapSeqStr(m *yaml.Node, key string, items []string) {
	seq := &yaml.Node{Kind: yaml.SequenceNode, Tag: "!!seq", Content: make([]*yaml.Node, 0, len(items))}
	for _, item := range items {
		seq.Content = append(seq.Content, &yaml.Node{Kind: yaml.ScalarNode, Tag: "!!str", Value: item})
	}
	setMapNode(m, key, seq)
}

func setMapNode(m *yaml.Node, key string, val *yaml.Node) {
	for i := 0; i+1 < len(m.Content); i += 2 {
		if m.Content[i].Value == key {
			m.Content[i+1] = val
			return
		}
	}
	m.Content = append(m.Content,
		&yaml.Node{Kind: yaml.ScalarNode, Tag: "!!str", Value: key},
		val,
	)
}

func deleteMapKey(m *yaml.Node, key string) {
	for i := 0; i+1 < len(m.Content); i += 2 {
		if m.Content[i].Value == key {
			m.Content = append(m.Content[:i], m.Content[i+2:]...)
			return
		}
	}
}
