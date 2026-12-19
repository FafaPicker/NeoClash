package neoclashcore

import (
	"github.com/metacubex/mihomo/component/resolver"
	"github.com/metacubex/mihomo/hub/executor"
	"github.com/metacubex/mihomo/hub/route"
	"github.com/metacubex/mihomo/tunnel/statistic"
)

// dormantConfigYAML swaps mihomo into an idle zero-listener state instead of calling
// executor.Shutdown(), because mihomo opens bbolt cache.db via sync.Once and cannot reopen it in-process.
const dormantConfigYAML = `
port: 0
socks-port: 0
mixed-port: 0
mode: rule
log-level: warning
tun:
  enable: false
dns:
  enable: false
proxies: []
proxy-groups: []
rules:
  - MATCH,DIRECT
`

func applyDormantConfig() error {
	route.ReCreateServer(&route.Config{})

	cfg, err := executor.ParseWithBytes([]byte(dormantConfigYAML))
	if err != nil {
		return err
	}
	executor.ApplyConfig(cfg, true)
	closeAllActiveConnections()
	resolver.ClearCache()
	return nil
}

func closeAllActiveConnections() {
	if statistic.DefaultManager == nil {
		return
	}
	statistic.DefaultManager.Range(func(c statistic.Tracker) bool {
		_ = c.Close()
		return true
	})
}
