package neoclashcore

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"net/netip"
	"net/url"
	"path/filepath"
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
	maxYAMLResolveDepth        = 64
	primaryBootstrapDoH        = "https://223.5.5.5/dns-query"
	secondaryBootstrapDoH      = "https://1.12.12.12/dns-query"
	primaryDomesticDoH         = "https://dns.alidns.com/dns-query"
	secondaryDomesticDoH       = "https://doh.pub/dns-query"
	primaryForeignDoH          = "https://cloudflare-dns.com/dns-query"
	secondaryForeignDoH        = "https://dns.google/dns-query"
)

var (
	cgnatPrefix     = netip.MustParsePrefix("100.64.0.0/10")
	benchmarkPrefix = netip.MustParsePrefix("198.18.0.0/15")

	// Networks excluded from DIRECT rules when bypass_lan is disabled so untrusted LAN/CGNAT
	// destinations stay subject to the tunnel policy instead of leaking out the physical NIC.
	localDirectBlockPrefixes = []netip.Prefix{
		netip.MustParsePrefix("10.0.0.0/8"),
		netip.MustParsePrefix("172.16.0.0/12"),
		netip.MustParsePrefix("192.168.0.0/16"),
		netip.MustParsePrefix("100.64.0.0/10"),
		netip.MustParsePrefix("169.254.0.0/16"),
		netip.MustParsePrefix("224.0.0.0/4"),
		netip.MustParsePrefix("fe80::/10"),
		netip.MustParsePrefix("fc00::/7"),
		netip.MustParsePrefix("ff00::/8"),
	}
)

// OverrideOptions mirrors Kotlin DataStore structured overrides serialized as JSON.
type OverrideOptions struct {
	ControllerPort       int      `json:"controller_port"`
	ControllerSecret     string   `json:"controller_secret"`
	ProxySecret          string   `json:"proxy_secret,omitempty"`
	MixedPort            int      `json:"mixed_port"`
	Mode                 string   `json:"mode"`
	TunStack             string   `json:"tun_stack"`
	TunMtu               int      `json:"tun_mtu"`
	EnableIpv6           bool     `json:"enable_ipv6"`
	BypassLan            *bool    `json:"bypass_lan,omitempty"`
	EnableDnsOverride    bool     `json:"enable_dns_override"`
	SystemDnsServers     []string `json:"system_dns_servers"`
	CustomDomesticDirect bool     `json:"custom_domestic_direct"`
	PrependRules         []string `json:"prepend_rules"`
	MinTestIntervalSec   int      `json:"min_test_interval_sec"`
	RuleProviderMirror   string   `json:"rule_provider_mirror"`
	UnifiedDelay         bool     `json:"unified_delay"`
	AllowGeoSite         bool     `json:"allow_geosite,omitempty"`
	AllowASN             bool     `json:"allow_asn,omitempty"`
	AllowInsecureTls     bool     `json:"allow_insecure_tls,omitempty"`
}

func (o OverrideOptions) bypassLanEnabled() bool {
	return o.BypassLan == nil || *o.BypassLan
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
	opts = opts.normalized()
	if opts.RuleProviderMirror != "" && !isHttpsURL(opts.RuleProviderMirror) {
		return opts, fmt.Errorf("rule_provider_mirror must use https://")
	}
	return opts, nil
}

// PatchConfigBytes applies the 4-stage pure AST override pipeline without discarding unknown proxy fields.
func PatchConfigBytes(baseYAML []byte, opts OverrideOptions) ([]byte, error) {
	opts = opts.normalized()
	if opts.RuleProviderMirror != "" && !isHttpsURL(opts.RuleProviderMirror) {
		return nil, fmt.Errorf("rule_provider_mirror must use https://")
	}
	root, err := parseRootMapping(baseYAML)
	if err != nil {
		return nil, err
	}

	enforceCoreRuntime(root, opts)
	primaryGroup, err := enforceBatteryAndProviders(root, opts)
	if err != nil {
		return nil, err
	}
	applyDnsOverride(root, opts, primaryGroup)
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
	// Resolve aliases, merge keys (<<), and duplicate mapping keys up front so later AST
	// sanitization cannot be bypassed via anchor inheritance or shadowed duplicate entries.
	resolved, err := resolveYAMLNode(&doc, 0, make(map[*yaml.Node]struct{}))
	if err != nil {
		return nil, err
	}
	if resolved.Kind != yaml.DocumentNode || len(resolved.Content) == 0 {
		return nil, fmt.Errorf("invalid yaml document structure")
	}
	if resolved.Content[0].Kind != yaml.MappingNode {
		return nil, fmt.Errorf("root yaml node must be a mapping")
	}
	return resolved, nil
}

func resolveYAMLNode(node *yaml.Node, depth int, expanding map[*yaml.Node]struct{}) (*yaml.Node, error) {
	if node == nil {
		return nil, nil
	}
	if depth > maxYAMLResolveDepth {
		return nil, fmt.Errorf("yaml nesting or alias expansion exceeds max depth %d", maxYAMLResolveDepth)
	}

	if node.Kind == yaml.AliasNode {
		if node.Alias == nil {
			return nil, fmt.Errorf("unresolved yaml alias: %s", node.Value)
		}
		if _, active := expanding[node.Alias]; active {
			return nil, fmt.Errorf("cyclic yaml alias detected: %s", node.Value)
		}
		expanding[node.Alias] = struct{}{}
		resolved, err := resolveYAMLNode(node.Alias, depth+1, expanding)
		delete(expanding, node.Alias)
		return resolved, err
	}

	clone := &yaml.Node{
		Kind:        node.Kind,
		Style:       node.Style,
		Tag:         node.Tag,
		Value:       node.Value,
		HeadComment: node.HeadComment,
		LineComment: node.LineComment,
		FootComment: node.FootComment,
		Line:        node.Line,
		Column:      node.Column,
	}

	switch node.Kind {
	case yaml.DocumentNode, yaml.SequenceNode:
		clone.Content = make([]*yaml.Node, 0, len(node.Content))
		for _, child := range node.Content {
			resolvedChild, err := resolveYAMLNode(child, depth+1, expanding)
			if err != nil {
				return nil, err
			}
			clone.Content = append(clone.Content, resolvedChild)
		}
		return clone, nil

	case yaml.MappingNode:
		if len(node.Content)%2 != 0 {
			return nil, fmt.Errorf("invalid yaml mapping with odd element count")
		}
		var mergedMaps []*yaml.Node
		indexByKey := make(map[string]int, len(node.Content)/2)
		out := make([]*yaml.Node, 0, len(node.Content))

		for i := 0; i+1 < len(node.Content); i += 2 {
			kRes, err := resolveYAMLNode(node.Content[i], depth+1, expanding)
			if err != nil {
				return nil, err
			}
			vRes, err := resolveYAMLNode(node.Content[i+1], depth+1, expanding)
			if err != nil {
				return nil, err
			}

			if kRes.Kind == yaml.ScalarNode && (kRes.Tag == "!!merge" || kRes.Value == "<<") {
				switch vRes.Kind {
				case yaml.MappingNode:
					mergedMaps = append(mergedMaps, vRes)
				case yaml.SequenceNode:
					for _, item := range vRes.Content {
						if item.Kind != yaml.MappingNode {
							return nil, fmt.Errorf("yaml merge sequence must contain only mappings")
						}
						mergedMaps = append(mergedMaps, item)
					}
				default:
					return nil, fmt.Errorf("yaml merge key must reference a mapping or sequence of mappings")
				}
				continue
			}

			if kRes.Kind == yaml.ScalarNode {
				if idx, exists := indexByKey[kRes.Value]; exists {
					// Duplicate explicit keys keep the last value so AST mirrors yaml.v3 decode semantics.
					out[idx+1] = vRes
					continue
				}
				indexByKey[kRes.Value] = len(out)
			}
			out = append(out, kRes, vRes)
		}

		// Earlier mappings in `<<: [*a, *b]` take precedence over later ones; explicit keys always win.
		for _, mm := range mergedMaps {
			for i := 0; i+1 < len(mm.Content); i += 2 {
				mk := mm.Content[i]
				mv := mm.Content[i+1]
				if mk.Kind == yaml.ScalarNode {
					if _, exists := indexByKey[mk.Value]; exists {
						continue
					}
					indexByKey[mk.Value] = len(out)
				}
				out = append(out, mk, mv)
			}
		}

		clone.Content = out
		return clone, nil

	default:
		return clone, nil
	}
}

func rootMap(doc *yaml.Node) *yaml.Node {
	return doc.Content[0]
}

func enforceCoreRuntime(doc *yaml.Node, opts OverrideOptions) {
	root := rootMap(doc)

	setMapInt(root, "mixed-port", opts.MixedPort)
	setMapBool(root, "allow-lan", false)
	setMapStr(root, "bind-address", "127.0.0.1")
	setMapStr(root, "mode", opts.Mode)
	setMapBool(root, "ipv6", opts.EnableIpv6)
	setMapBool(root, "unified-delay", opts.UnifiedDelay)
	setMapStr(root, "find-process-mode", "off")
	setMapBool(root, "geodata-mode", false)
	setMapStr(root, "geodata-loader", "memconservative")
	setMapBool(root, "geo-auto-update", false)

	// Strip untrusted inbound, host-spoofing, custom-CA, desktop controller, geo-downloader, and Linux-only keys.
	// Secrets are intentionally omitted from disk YAML and injected in memory by ApplyTunConfig/ApplyStagedTunConfig.
	for _, key := range []string{
		"port",
		"socks-port",
		"redir-port",
		"tproxy-port",
		"ss-config",
		"vmess-config",
		"authentication",
		"skip-auth-prefixes",
		"lan-allowed-ips",
		"lan-disallowed-ips",
		"listeners",
		"tunnels",
		"tuic-server",
		"hosts",
		"tls",
		"ntp",
		"iptables",
		"geox-url",
		"geo-update-interval",
		"external-controller",
		"external-controller-tls",
		"external-controller-unix",
		"external-controller-pipe",
		"external-controller-cors",
		"external-controller-routing-mark",
		"external-doh-server",
		"secret",
		"external-ui",
		"external-ui-url",
		"external-ui-name",
		"inbound-tfo",
		"inbound-mptcp",
		"ebpf",
		"routing-mark",
		"interface-name",
	} {
		deleteMapKey(root, key)
	}
	if opts.ControllerPort > 0 {
		setMapStr(root, "external-controller", fmt.Sprintf("127.0.0.1:%d", opts.ControllerPort))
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
	// Always keep an IPv6 address on TUN so captured IPv6 packets can be fast-rejected when IPv6 is disabled.
	setMapSeqStr(tunNode, "inet6-address", []string{defaultTunInet6Address})
	// Strip static FD/device and platform-specific package/UID/route-set keys controlled by VpnService.
	for _, key := range []string{
		"file-descriptor",
		"device",
		"include-package",
		"exclude-package",
		"include-uid",
		"exclude-uid",
		"route-address-set",
		"route-exclude-address-set",
		"auto-redirect",
	} {
		deleteMapKey(tunNode, key)
	}

	// Replace sniffer wholesale so untrusted base YAML cannot bypass domain rules via skip-dst-address/skip-domain.
	snifferNode := &yaml.Node{Kind: yaml.MappingNode, Tag: "!!map"}
	setMapBool(snifferNode, "enable", true)
	setMapBool(snifferNode, "force-dns-mapping", true)
	setMapBool(snifferNode, "parse-pure-ip", true)
	setMapBool(snifferNode, "override-destination", true)
	sniffMap := ensureMapping(snifferNode, "sniff")
	httpCfg := ensureMapping(sniffMap, "HTTP")
	setMapSeqStr(httpCfg, "ports", []string{"80", "8080-8880"})
	setMapBool(httpCfg, "override-destination", true)
	tlsCfg := ensureMapping(sniffMap, "TLS")
	setMapSeqStr(tlsCfg, "ports", []string{"443", "8443"})
	quicCfg := ensureMapping(sniffMap, "QUIC")
	setMapSeqStr(quicCfg, "ports", []string{"443", "8443"})
	setMapSeqStr(snifferNode, "skip-domain", []string{"Mijia Cloud", "+.push.apple.com"})
	setMapNode(root, "sniffer", snifferNode)
}

func enforceBatteryAndProviders(doc *yaml.Node, opts OverrideOptions) (string, error) {
	root := rootMap(doc)

	if proxiesNode := getMapValue(root, "proxies"); proxiesNode != nil && proxiesNode.Kind == yaml.SequenceNode {
		for _, p := range proxiesNode.Content {
			if p.Kind != yaml.MappingNode {
				continue
			}
			deleteMapKey(p, "interface-name")
			deleteMapKey(p, "routing-mark")
			if !opts.AllowInsecureTls {
				if getMapValue(p, "skip-cert-verify") != nil {
					setMapBool(p, "skip-cert-verify", false)
				}
				if pluginOpts := getMapValue(p, "plugin-opts"); pluginOpts != nil && pluginOpts.Kind == yaml.MappingNode {
					if getMapValue(pluginOpts, "skip-cert-verify") != nil {
						setMapBool(pluginOpts, "skip-cert-verify", false)
					}
				}
			}
		}
	}

	if groupsNode := getMapValue(root, "proxy-groups"); groupsNode != nil && groupsNode.Kind == yaml.SequenceNode {
		for _, g := range groupsNode.Content {
			if g.Kind != yaml.MappingNode {
				continue
			}
			gType := strings.ToLower(getMapScalar(g, "type"))
			if gType == "url-test" || gType == "fallback" || gType == "load-balance" {
				setMapBool(g, "lazy", true)
				clampMinInterval(g, opts.MinTestIntervalSec)
			}
		}
	}

	primaryGroup := selectPrimaryProxyGroup(root)

	if ppNode := getMapValue(root, "proxy-providers"); ppNode != nil && ppNode.Kind == yaml.MappingNode {
		for i := 0; i+1 < len(ppNode.Content); i += 2 {
			providerKey := ppNode.Content[i].Value
			provider := ppNode.Content[i+1]
			if provider.Kind != yaml.MappingNode {
				continue
			}
			pType := strings.ToLower(getMapScalar(provider, "type"))
			if getMapValue(provider, "path") != nil || pType == "http" || pType == "file" {
				setMapStr(provider, "path", safeProviderPath("pp", providerKey, provider))
			}
			if pType == "http" {
				rawURL := getMapScalar(provider, "url")
				if !isHttpsURL(rawURL) {
					return "", fmt.Errorf("proxy-provider %q url must use https://", providerKey)
				}
				clampMinInterval(provider, defaultMinProviderInterval)
				if isGitHubURL(rawURL) && opts.RuleProviderMirror != "" && !strings.HasPrefix(rawURL, opts.RuleProviderMirror) {
					setMapStr(provider, "url", opts.RuleProviderMirror+rawURL)
				}
				// Do not inject proxy=primaryGroup into proxy-providers to avoid cyclic group references.
			}
			if existingOverride := getMapValue(provider, "override"); existingOverride != nil && existingOverride.Kind == yaml.MappingNode {
				deleteMapKey(existingOverride, "interface-name")
				deleteMapKey(existingOverride, "routing-mark")
			}
			if !opts.AllowInsecureTls {
				// Remote provider nodes are parsed at runtime outside PatchConfigBytes, so enforce
				// skip-cert-verify=false via mihomo's provider override and drop arbitrary override-expr.
				overrideNode := ensureMapping(provider, "override")
				setMapBool(overrideNode, "skip-cert-verify", false)
				deleteMapKey(overrideNode, "override-expr")
				deleteMapKey(overrideNode, "interface-name")
				deleteMapKey(overrideNode, "routing-mark")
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
		for i := 0; i+1 < len(rpNode.Content); i += 2 {
			providerKey := rpNode.Content[i].Value
			provider := rpNode.Content[i+1]
			if provider.Kind != yaml.MappingNode {
				continue
			}
			pType := strings.ToLower(getMapScalar(provider, "type"))
			if getMapValue(provider, "path") != nil || pType == "http" || pType == "file" {
				setMapStr(provider, "path", safeProviderPath("rp", providerKey, provider))
			}
			if pType != "http" {
				continue
			}
			rawURL := getMapScalar(provider, "url")
			if !isHttpsURL(rawURL) {
				return "", fmt.Errorf("rule-provider %q url must use https://", providerKey)
			}
			clampMinInterval(provider, defaultMinProviderInterval)
			if isGitHubURL(rawURL) && opts.RuleProviderMirror != "" && !strings.HasPrefix(rawURL, opts.RuleProviderMirror) {
				setMapStr(provider, "url", opts.RuleProviderMirror+rawURL)
			}
			// Bind remote rule-providers to the primary proxy group so fetches do not bypass the tunnel directly.
			if getMapScalar(provider, "proxy") == "" && primaryGroup != "" {
				setMapStr(provider, "proxy", primaryGroup)
			}
		}
	}
	return primaryGroup, nil
}

// selectPrimaryProxyGroup prefers the group referenced by MATCH/FINAL before falling back to
// non-hidden select groups, avoiding ad-block or direct-only groups placed first in subscriptions.
func selectPrimaryProxyGroup(root *yaml.Node) string {
	groupsNode := getMapValue(root, "proxy-groups")
	if groupsNode == nil || groupsNode.Kind != yaml.SequenceNode {
		return ""
	}
	groupByName := make(map[string]*yaml.Node, len(groupsNode.Content))
	groups := make([]*yaml.Node, 0, len(groupsNode.Content))
	for _, g := range groupsNode.Content {
		if g.Kind != yaml.MappingNode {
			continue
		}
		name := getMapScalar(g, "name")
		if name == "" {
			continue
		}
		groupByName[name] = g
		groups = append(groups, g)
	}
	if len(groups) == 0 {
		return ""
	}

	rules := getMapSeqStr(root, "rules")
	for i := len(rules) - 1; i >= 0; i-- {
		parts := strings.Split(rules[i], ",")
		if len(parts) < 2 {
			continue
		}
		ruleType := strings.ToUpper(strings.TrimSpace(parts[0]))
		if ruleType != "MATCH" && ruleType != "FINAL" {
			continue
		}
		target := strings.TrimSpace(parts[1])
		if g, ok := groupByName[target]; ok && !isOnlyDirectOrRejectGroup(g) {
			return target
		}
	}

	for _, g := range groups {
		if isHiddenGroup(g) || !strings.EqualFold(getMapScalar(g, "type"), "select") {
			continue
		}
		if isOnlyDirectOrRejectGroup(g) {
			continue
		}
		if first := firstGroupMember(g); first == "REJECT" || first == "REJECT-DROP" {
			continue
		}
		return getMapScalar(g, "name")
	}

	for _, g := range groups {
		if !isHiddenGroup(g) && !isOnlyDirectOrRejectGroup(g) {
			return getMapScalar(g, "name")
		}
	}

	return getMapScalar(groups[0], "name")
}

func isHiddenGroup(g *yaml.Node) bool {
	return strings.EqualFold(getMapScalar(g, "hidden"), "true")
}

func firstGroupMember(g *yaml.Node) string {
	members := getMapSeqStr(g, "proxies")
	if len(members) == 0 {
		return ""
	}
	return strings.ToUpper(strings.TrimSpace(members[0]))
}

func isOnlyDirectOrRejectGroup(g *yaml.Node) bool {
	members := getMapSeqStr(g, "proxies")
	if len(members) == 0 {
		// Groups backed by include-all / use providers omit explicit inline proxy lists.
		return false
	}
	for _, m := range members {
		upper := strings.ToUpper(strings.TrimSpace(m))
		if upper != "DIRECT" && upper != "REJECT" && upper != "REJECT-DROP" {
			return false
		}
	}
	return true
}

// Isolate provider cache files under ./providers/ with hashed names so malicious paths cannot overwrite Country.mmdb.
func safeProviderPath(prefix, name string, provider *yaml.Node) string {
	sum := sha256.Sum256([]byte(prefix + ":" + name))
	ext := ".yaml"
	if strings.EqualFold(getMapScalar(provider, "format"), "mrs") ||
		strings.EqualFold(filepath.Ext(getMapScalar(provider, "path")), ".mrs") {
		ext = ".mrs"
	}
	return fmt.Sprintf("./providers/%s_%s%s", prefix, hex.EncodeToString(sum[:6]), ext)
}

func applyDnsOverride(doc *yaml.Node, opts OverrideOptions, primaryGroup string) {
	root := rootMap(doc)
	dnsNode := ensureMapping(root, "dns")
	deleteMapKey(dnsNode, "listen")
	deleteMapKey(dnsNode, "listen-routing-mark")
	// Only append public system DNS IPs to bootstrap default-nameserver so LAN gateway addresses never stall on 5G.
	validSystemDNS := filterPublicIPs(opts.SystemDnsServers)

	if !opts.EnableDnsOverride {
		existingBootstrap := getMapSeqStr(dnsNode, "default-nameserver")
		cleanBootstrap := filterValidBootstrapEntries(existingBootstrap)
		cleanBootstrap = appendUniqueStr(cleanBootstrap, primaryBootstrapDoH, secondaryBootstrapDoH)
		cleanBootstrap = appendUniqueStr(cleanBootstrap, validSystemDNS...)
		setMapSeqStr(dnsNode, "default-nameserver", cleanBootstrap)

		if !opts.AllowGeoSite {
			stripGeoSiteKeysFromMap(getMapValue(dnsNode, "nameserver-policy"))
			stripGeoSiteKeysFromMap(getMapValue(dnsNode, "proxy-server-nameserver-policy"))
			if ff := getMapValue(dnsNode, "fallback-filter"); ff != nil && ff.Kind == yaml.MappingNode {
				deleteMapKey(ff, "geosite")
			}
		}
		return
	}

	// Use pure-IP DoH endpoints by default to avoid plaintext UDP/53 bootstrap queries on cellular links.
	bootstrap := appendUniqueStr([]string{primaryBootstrapDoH, secondaryBootstrapDoH}, validSystemDNS...)
	setMapSeqStr(dnsNode, "default-nameserver", bootstrap)

	setMapBool(dnsNode, "enable", true)
	setMapBool(dnsNode, "ipv6", opts.EnableIpv6)
	setMapBool(dnsNode, "use-hosts", false)
	setMapBool(dnsNode, "use-system-hosts", false)
	setMapStr(dnsNode, "enhanced-mode", "fake-ip")
	setMapStr(dnsNode, "fake-ip-range", defaultFakeIPRange)
	setMapStr(dnsNode, "cache-algorithm", "arc")

	// Drop concurrent fallback racing and untrusted DNS policy/subnet keys inherited from base YAML.
	for _, key := range []string{
		"fallback",
		"fallback-filter",
		"edns-client-subnet",
		"proxy-server-nameserver-policy",
		"direct-nameserver-follow-policy",
		"fake-ip-filter-mode",
	} {
		deleteMapKey(dnsNode, key)
	}

	domesticDoH := []string{primaryDomesticDoH, secondaryDomesticDoH}
	setMapSeqStr(dnsNode, "proxy-server-nameserver", domesticDoH)
	setMapSeqStr(dnsNode, "direct-nameserver", domesticDoH)

	switch opts.Mode {
	case "direct":
		setMapBool(dnsNode, "respect-rules", false)
		setMapSeqStr(dnsNode, "nameserver", domesticDoH)
		deleteMapKey(dnsNode, "nameserver-policy")

	case "global":
		setMapBool(dnsNode, "respect-rules", true)
		if hasAnyProxyOrProvider(root) || primaryGroup != "" {
			setMapSeqStr(dnsNode, "nameserver", buildForeignDoHServers("GLOBAL"))
		} else {
			setMapSeqStr(dnsNode, "nameserver", domesticDoH)
		}
		// Omit nameserver-policy in Global mode so +.cn and LAN domains cannot leak to domestic DoH.
		deleteMapKey(dnsNode, "nameserver-policy")

	default:
		setMapBool(dnsNode, "respect-rules", true)
		proxyTag := primaryGroup
		if proxyTag == "" && hasAnyProxyOrProvider(root) {
			proxyTag = "GLOBAL"
		}
		if proxyTag != "" {
			setMapSeqStr(dnsNode, "nameserver", buildForeignDoHServers(proxyTag))
		} else {
			setMapSeqStr(dnsNode, "nameserver", domesticDoH)
		}

		// Replace nameserver-policy wholesale so untrusted subscription policies cannot override DoH.
		policyNode := &yaml.Node{Kind: yaml.MappingNode, Tag: "!!map"}
		if opts.CustomDomesticDirect {
			setMapSeqStr(policyNode, "+.cn", domesticDoH)
		}
		if opts.bypassLanEnabled() {
			setMapSeqStr(policyNode, "+.lan,+.local,localhost.ptlogin2.qq.com,+.msftconnecttest.com,+.msftncsi.com,time.*.com,time.*.gov,time.*.edu.cn,ntp.*.com,+.pool.ntp.org", domesticDoH)
		}
		if len(policyNode.Content) > 0 {
			setMapNode(dnsNode, "nameserver-policy", policyNode)
		} else {
			deleteMapKey(dnsNode, "nameserver-policy")
		}
	}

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
}

func stripGeoSiteKeysFromMap(m *yaml.Node) {
	if m == nil || m.Kind != yaml.MappingNode {
		return
	}
	out := make([]*yaml.Node, 0, len(m.Content))
	for i := 0; i+1 < len(m.Content); i += 2 {
		if strings.HasPrefix(strings.ToLower(strings.TrimSpace(m.Content[i].Value)), "geosite:") {
			continue
		}
		out = append(out, m.Content[i], m.Content[i+1])
	}
	m.Content = out
}

func buildForeignDoHServers(proxyTag string) []string {
	raw := []string{primaryForeignDoH, secondaryForeignDoH}
	if proxyTag == "" || strings.ContainsAny(proxyTag, "&=") {
		return raw
	}
	out := make([]string, 0, len(raw))
	for _, s := range raw {
		u, err := url.Parse(s)
		if err != nil {
			out = append(out, s)
			continue
		}
		u.Fragment = proxyTag
		out = append(out, u.String())
	}
	return out
}

func hasAnyProxyOrProvider(root *yaml.Node) bool {
	if p := getMapValue(root, "proxies"); p != nil && p.Kind == yaml.SequenceNode && len(p.Content) > 0 {
		return true
	}
	if pp := getMapValue(root, "proxy-providers"); pp != nil && pp.Kind == yaml.MappingNode && len(pp.Content) > 0 {
		return true
	}
	return false
}

func applyCustomRules(doc *yaml.Node, opts OverrideOptions) {
	root := rootMap(doc)
	bypassLan := opts.bypassLanEnabled()

	if subRulesNode := getMapValue(root, "sub-rules"); subRulesNode != nil && subRulesNode.Kind == yaml.MappingNode {
		for i := 0; i+1 < len(subRulesNode.Content); i += 2 {
			subList := getMapSeqStrFromNode(subRulesNode.Content[i+1])
			filtered := filterExistingRules(subList, opts, bypassLan)
			setSeqStrNode(subRulesNode.Content[i+1], filtered)
		}
	}

	existing := getMapSeqStr(root, "rules")

	var prefix []string
	// Fast-reject captured IPv6 packets when IPv6 routing is disabled so Happy Eyeballs falls back to IPv4 immediately.
	if !opts.EnableIpv6 {
		prefix = append(prefix, "IP-CIDR6,::/0,REJECT,no-resolve")
	}
	for _, r := range opts.PrependRules {
		trimmed := strings.TrimSpace(r)
		if trimmed != "" {
			prefix = append(prefix, trimmed)
		}
	}

	if opts.CustomDomesticDirect {
		if bypassLan {
			prefix = append(prefix,
				"IP-CIDR,127.0.0.0/8,DIRECT,no-resolve",
				"IP-CIDR,10.0.0.0/8,DIRECT,no-resolve",
				"IP-CIDR,172.16.0.0/12,DIRECT,no-resolve",
				"IP-CIDR,192.168.0.0/16,DIRECT,no-resolve",
				"IP-CIDR,100.64.0.0/10,DIRECT,no-resolve",
				"IP-CIDR6,fc00::/7,DIRECT,no-resolve",
				"IP-CIDR6,fe80::/10,DIRECT,no-resolve",
			)
		} else {
			prefix = append(prefix, "IP-CIDR,127.0.0.0/8,DIRECT,no-resolve")
		}
	}

	filteredExisting := filterExistingRules(existing, opts, bypassLan)

	merged := make([]string, 0, len(prefix)+len(filteredExisting)+1)
	seen := make(map[string]struct{}, len(prefix)+len(filteredExisting)+1)
	for _, r := range prefix {
		if shouldStripUnsupportedRule(r, opts.AllowGeoSite, opts.AllowASN) {
			continue
		}
		if _, ok := seen[r]; !ok {
			seen[r] = struct{}{}
			merged = append(merged, r)
		}
	}

	hasGeoIPCN := false
	for _, r := range filteredExisting {
		if strings.HasPrefix(strings.ToUpper(r), "GEOIP,CN,") {
			hasGeoIPCN = true
			break
		}
	}

	geoInserted := false
	for _, trimmed := range filteredExisting {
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

func filterExistingRules(rules []string, opts OverrideOptions, bypassLan bool) []string {
	out := make([]string, 0, len(rules))
	for _, r := range rules {
		trimmed := strings.TrimSpace(r)
		if trimmed == "" || shouldStripUnsupportedRule(trimmed, opts.AllowGeoSite, opts.AllowASN) {
			continue
		}
		if !bypassLan && isDisallowedLocalDirectRule(trimmed) {
			continue
		}
		out = append(out, trimmed)
	}
	return out
}

func isDisallowedLocalDirectRule(rule string) bool {
	parts := strings.Split(rule, ",")
	if len(parts) < 3 {
		return false
	}
	ruleType := strings.ToUpper(strings.TrimSpace(parts[0]))
	if ruleType != "IP-CIDR" && ruleType != "IP-CIDR6" {
		return false
	}
	if !strings.EqualFold(strings.TrimSpace(parts[2]), "DIRECT") {
		return false
	}
	prefix, err := netip.ParsePrefix(strings.TrimSpace(parts[1]))
	if err != nil || prefix.Bits() == 0 {
		return false
	}
	for _, blocked := range localDirectBlockPrefixes {
		if blocked.Addr().Is4() == prefix.Addr().Is4() && blocked.Bits() <= prefix.Bits() && blocked.Overlaps(prefix) {
			return true
		}
	}
	return false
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

func isHttpsURL(rawURL string) bool {
	u, err := url.Parse(strings.TrimSpace(rawURL))
	if err != nil {
		return false
	}
	return strings.EqualFold(u.Scheme, "https") && u.Host != ""
}

func isGitHubURL(rawURL string) bool {
	u, err := url.Parse(strings.TrimSpace(rawURL))
	if err != nil {
		return false
	}
	host := strings.ToLower(u.Hostname())
	return host == "github.com" || host == "raw.githubusercontent.com" || host == "gist.githubusercontent.com"
}

// Strip GEOSITE / IP-ASN rules when local databases are absent so startup never blocks on GitHub downloads over 5G.
func shouldStripUnsupportedRule(rule string, allowGeoSite, allowASN bool) bool {
	upper := strings.ToUpper(strings.TrimSpace(rule))
	if !allowGeoSite && strings.HasPrefix(upper, "GEOSITE,") {
		return true
	}
	if !allowASN && strings.HasPrefix(upper, "IP-ASN,") {
		return true
	}
	return false
}

func filterValidBootstrapEntries(items []string) []string {
	var out []string
	seen := make(map[string]struct{}, len(items))
	for _, item := range items {
		candidate := strings.TrimSpace(item)
		if candidate == "" {
			continue
		}
		if addr, err := netip.ParseAddr(candidate); err == nil {
			canonical := addr.Unmap().String()
			if _, ok := seen[canonical]; !ok {
				seen[canonical] = struct{}{}
				out = append(out, canonical)
			}
			continue
		}
		u, err := url.Parse(candidate)
		if err != nil {
			continue
		}
		scheme := strings.ToLower(u.Scheme)
		if scheme != "https" && scheme != "tls" {
			continue
		}
		if _, err := netip.ParseAddr(u.Hostname()); err != nil {
			continue
		}
		if _, ok := seen[candidate]; !ok {
			seen[candidate] = struct{}{}
			out = append(out, candidate)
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
	return getMapSeqStrFromNode(getMapValue(m, key))
}

func getMapSeqStrFromNode(seq *yaml.Node) []string {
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

func setSeqStrNode(seq *yaml.Node, items []string) {
	if seq == nil || seq.Kind != yaml.SequenceNode {
		return
	}
	seq.Content = make([]*yaml.Node, 0, len(items))
	for _, item := range items {
		seq.Content = append(seq.Content, &yaml.Node{Kind: yaml.ScalarNode, Tag: "!!str", Value: item})
	}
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
	if m == nil || m.Kind != yaml.MappingNode {
		return
	}
	out := make([]*yaml.Node, 0, len(m.Content))
	for i := 0; i+1 < len(m.Content); i += 2 {
		if m.Content[i].Value == key {
			continue
		}
		out = append(out, m.Content[i], m.Content[i+1])
	}
	m.Content = out
}
