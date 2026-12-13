package main

import (
	"embed"
	"encoding/json"
	"io/fs"
	"net"
	"net/http"
	"strings"
	"time"
)

//go:embed ui
var uiFS embed.FS

type API struct {
	core  *Core
	prefs *Prefs
	log   *Log
	upd   *Updater
	token string
	quit  func()
}

func (a *API) handler() http.Handler {
	mux := http.NewServeMux()
	sub, _ := fs.Sub(uiFS, "ui")
	mux.Handle("/", http.FileServer(http.FS(sub)))
	api := func(path string, f func(w http.ResponseWriter, r *http.Request)) {
		mux.HandleFunc(path, func(w http.ResponseWriter, r *http.Request) {
			// only our own page knows the token; a custom header cannot be sent cross-site without CORS
			if r.Header.Get("X-Token") != a.token {
				http.Error(w, "forbidden", http.StatusForbidden)
				return
			}
			w.Header().Set("Cache-Control", "no-store")
			f(w, r)
		})
	}
	writeJSON := func(w http.ResponseWriter, v any) {
		w.Header().Set("Content-Type", "application/json; charset=utf-8")
		_ = json.NewEncoder(w).Encode(v)
	}
	saveFailed := func(w http.ResponseWriter, err error) bool {
		if err == nil {
			return false
		}
		w.Header().Set("Content-Type", "application/json; charset=utf-8")
		w.WriteHeader(http.StatusInternalServerError)
		writeJSON(w, map[string]any{"ok": false, "error": "Не удалось сохранить настройки: " + err.Error()})
		return true
	}
	body := func(r *http.Request) map[string]any {
		var m map[string]any
		_ = json.NewDecoder(r.Body).Decode(&m)
		if m == nil {
			m = map[string]any{}
		}
		return m
	}
	api("/api/design", func(w http.ResponseWriter, r *http.Request) {
		name, _ := body(r)["design"].(string)
		if name != "Aurora" && name != "Minimal" && name != "Pro" {
			http.Error(w, "unknown design", http.StatusBadRequest)
			return
		}
		if saveFailed(w, a.prefs.Update(func(d *PrefsData) { d.Design = name })) {
			return
		}
		writeJSON(w, true)
	})
	api("/api/state", func(w http.ResponseWriter, r *http.Request) {
		var news []string
		if r.URL.Query().Get("traffic") == "1" {
			a.core.requestTraffic()
		}
		if seen := a.prefs.seenVersion(); seen != Version {
			news = whatsNew(seen)
		}
		writeJSON(w, map[string]any{"s": a.core.View(), "update": a.upd.View(), "news": news, "design": a.prefs.Get().Design})
	})
	api("/api/news/seen", func(w http.ResponseWriter, r *http.Request) {
		if saveFailed(w, a.prefs.Update(func(d *PrefsData) { d.SeenVer = Version })) {
			return
		}
		writeJSON(w, true)
	})
	api("/api/update/install", func(w http.ResponseWriter, r *http.Request) { a.upd.Install(); writeJSON(w, true) })
	api("/api/update/check", func(w http.ResponseWriter, r *http.Request) {
		beta, _ := body(r)["beta"].(bool)
		a.upd.Check(beta)
		writeJSON(w, a.upd.View())
	})
	api("/api/apps", func(w http.ResponseWriter, r *http.Request) {
		writeJSON(w, map[string]any{"bypass": a.prefs.Get().BypassApps, "running": runningApps()})
	})
	api("/api/apps/set", func(w http.ResponseWriter, r *http.Request) {
		var list []string
		seen := map[string]bool{}
		if arr, ok := body(r)["list"].([]any); ok {
			for _, v := range arr {
				n := strings.TrimSpace(str(v))
				if n == "" || seen[strings.ToLower(n)] {
					continue
				}
				if !strings.HasSuffix(strings.ToLower(n), ".exe") {
					n += ".exe"
				}
				seen[strings.ToLower(n)] = true
				list = append(list, n)
			}
		}
		if saveFailed(w, a.prefs.Update(func(d *PrefsData) { d.BypassApps = list })) {
			return
		}
		a.core.Restart()
		writeJSON(w, true)
	})
	api("/api/sites", func(w http.ResponseWriter, r *http.Request) {
		var list []map[string]string
		for _, s := range a.prefs.Get().DirectSites {
			list = append(list, map[string]string{"site": s, "label": SiteLabel(s), "scope": siteScope(s)})
		}
		writeJSON(w, map[string]any{"sites": list})
	})
	api("/api/sites/set", func(w http.ResponseWriter, r *http.Request) {
		var parts []string
		if arr, ok := body(r)["list"].([]any); ok {
			for _, v := range arr {
				parts = append(parts, str(v))
			}
		}
		list := ParseSites(strings.Join(parts, "\n"))
		if saveFailed(w, a.prefs.Update(func(d *PrefsData) { d.DirectSites = list })) {
			return
		}
		a.core.Restart()
		writeJSON(w, true)
	})
	api("/api/sites/parse", func(w http.ResponseWriter, r *http.Request) {
		var list []map[string]string
		for _, s := range ParseSites(str(body(r)["text"])) {
			list = append(list, map[string]string{"site": s, "label": SiteLabel(s), "scope": siteScope(s)})
		}
		writeJSON(w, map[string]any{"sites": list})
	})
	api("/api/toggle", func(w http.ResponseWriter, r *http.Request) { a.core.Toggle(); writeJSON(w, true) })
	api("/api/servers", func(w http.ResponseWriter, r *http.Request) {
		writeJSON(w, map[string]any{"servers": a.core.Servers(), "pinned": a.prefs.Get().Pinned})
	})
	api("/api/pin", func(w http.ResponseWriter, r *http.Request) {
		if saveFailed(w, a.core.Pin(str(body(r)["name"]))) {
			return
		}
		writeJSON(w, true)
	})
	api("/api/off", func(w http.ResponseWriter, r *http.Request) {
		b := body(r)
		off, _ := b["off"].(bool)
		if saveFailed(w, a.core.SetOff(str(b["name"]), off)) {
			return
		}
		writeJSON(w, true)
	})
	api("/api/role", func(w http.ResponseWriter, r *http.Request) {
		b := body(r)
		if saveFailed(w, a.core.SetRole(str(b["name"]), str(b["role"]))) {
			return
		}
		writeJSON(w, true)
	})
	api("/api/server-edit", func(w http.ResponseWriter, r *http.Request) {
		var edit serverEdit
		list := a.core.Servers()
		if json.NewDecoder(r.Body).Decode(&edit) != nil || !edit.valid(list) {
			w.WriteHeader(http.StatusBadRequest)
			writeJSON(w, map[string]string{"error": "Список серверов изменился. Откройте меню заново"})
			return
		}
		if saveFailed(w, a.prefs.Update(func(d *PrefsData) { edit.apply(d, list) })) {
			return
		}
		writeJSON(w, true)
	})
	api("/api/apply", func(w http.ResponseWriter, r *http.Request) {
		for _, s := range a.core.Servers() {
			if !s.Off {
				a.core.Restart()
				writeJSON(w, true)
				return
			}
		}
		a.core.Disconnect("Все серверы отключены")
		writeJSON(w, false)
	})
	api("/api/ping-all", func(w http.ResponseWriter, r *http.Request) { a.core.PingAll(); writeJSON(w, true) })
	api("/api/ping-current", func(w http.ResponseWriter, r *http.Request) { a.core.PingCurrent(); writeJSON(w, true) })
	api("/api/subs", func(w http.ResponseWriter, r *http.Request) {
		d := a.prefs.Get()
		var list []map[string]any
		for _, u := range d.Subs {
			list = append(list, map[string]any{"url": u, "name": a.prefs.SubLabel(u), "ring": Ring(d.Infos[u], time.Now())})
		}
		writeJSON(w, map[string]any{"subs": list, "updated": d.SubUpdated, "allowHttpSubs": d.AllowHTTPSubs, "dnsFilter": d.DNSFilter, "ruDirect": d.RuDirect, "blockedVpn": d.BlockedVPN, "autoStart": d.AutoStart,
			"autorun": AutostartEnabled(), "summary": a.core.View().Summary})
	})
	api("/api/subs/add", func(w http.ResponseWriter, r *http.Request) {
		b := body(r)
		u := strings.TrimSpace(str(b["url"]))
		if !looksLikeLink(u) {
			writeJSON(w, map[string]any{"ok": false, "error": "Это не похоже на ссылку на подписку"})
			return
		}
		needsConsent := isCleartextSub(u) && !a.prefs.Get().AllowHTTPSubs
		confirmed, _ := b["allowHttp"].(bool)
		if needsConsent && !confirmed {
			writeJSON(w, map[string]any{"ok": false, "needsHttpConsent": true, "error": "Используйте HTTPS или разрешите HTTP"})
			return
		}
		added, err := a.prefs.AddSub(u, needsConsent)
		if saveFailed(w, err) {
			return
		}
		if !added {
			writeJSON(w, map[string]any{"ok": false, "error": "Эта подписка уже добавлена"})
			return
		}
		a.core.Restart()
		writeJSON(w, map[string]any{"ok": true})
	})
	api("/api/subs/remove", func(w http.ResponseWriter, r *http.Request) {
		if saveFailed(w, a.prefs.RemoveSub(str(body(r)["url"]))) {
			return
		}
		a.core.Restart()
		writeJSON(w, true)
	})
	api("/api/settings", func(w http.ResponseWriter, r *http.Request) {
		b := body(r)
		if saveFailed(w, a.prefs.Update(func(d *PrefsData) {
			if v, ok := b["dnsFilter"].(bool); ok {
				d.DNSFilter = v
			}
			if v, ok := b["ruDirect"].(bool); ok {
				d.RuDirect = v
			}
			if v, ok := b["allowHttpSubs"].(bool); ok && d.AllowHTTPSubs != v {
				d.AllowHTTPSubs = v
				d.SubUpdated = 0
			}
			if v, ok := b["blockedVpn"].(bool); ok {
				d.BlockedVPN = v
			}
			if v, ok := b["autoStart"].(bool); ok {
				d.AutoStart = v
			}
		})) {
			return
		}
		if _, only := b["autoStart"]; !only || len(b) > 1 {
			a.core.Restart()
		}
		writeJSON(w, true)
	})
	api("/api/autorun", func(w http.ResponseWriter, r *http.Request) {
		on, _ := body(r)["on"].(bool)
		if err := SetAutostart(on); err != nil {
			a.log.Add("Автозапуск: " + err.Error())
			writeJSON(w, map[string]any{"ok": false, "error": err.Error(), "on": AutostartEnabled()})
			return
		}
		if on {
			a.log.Add("Автозапуск включён: " + installedExe())
		} else {
			a.log.Add("Автозапуск выключен")
		}
		writeJSON(w, map[string]any{"ok": true, "on": AutostartEnabled()})
	})
	api("/api/refresh", func(w http.ResponseWriter, r *http.Request) {
		if saveFailed(w, a.prefs.Update(func(d *PrefsData) { d.SubUpdated = 0 })) {
			return
		}
		a.core.refreshSubscriptions()
		writeJSON(w, true)
	})
	api("/api/log", func(w http.ResponseWriter, r *http.Request) { writeJSON(w, map[string]string{"text": a.log.Text()}) })
	api("/api/quit", func(w http.ResponseWriter, r *http.Request) { writeJSON(w, true); go a.quit() })
	return mux
}

func looksLikeLink(v string) bool {
	low := strings.ToLower(v)
	for _, p := range []string{"https://", "http://", "vless://", "vmess://", "trojan://", "ss://", "hy2://", "hysteria2://"} {
		if strings.HasPrefix(low, p) && len(v) > len(p)+3 {
			return true
		}
	}
	return false
}

// Serve starts the local UI server on 127.0.0.1 and returns its address.
func (a *API) Serve() (string, error) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return "", err
	}
	go func() { _ = http.Serve(ln, a.handler()) }()
	return ln.Addr().String(), nil
}
