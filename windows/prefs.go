package main

import (
	"crypto/sha1"
	"encoding/hex"
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"
)

// Prefs is stored as JSON in the data folder; subscription bodies live in subs/<hash>.txt.
type Prefs struct {
	mu   sync.Mutex
	path string
	dir  string
	D    PrefsData
}

type PrefsData struct {
	Design        string            `json:"design,omitempty"`
	Subs          []string          `json:"subs"`
	AllowHTTPSubs bool              `json:"allow_http_subs"`
	Names         map[string]string `json:"names"`
	Infos         map[string]string `json:"sub_info"`     // subscription-userinfo header per subscription
	Reminded      map[string]string `json:"sub_reminded"` // "expire:days" of the last end-of-subscription reminder
	Pinned        string            `json:"pinned"`
	Off           []string          `json:"off"`
	Roles         map[string]string `json:"roles"` // server name -> regular | lte | both, set by the user
	DNSFilter     bool              `json:"dns_filter"`
	RuDirect      bool              `json:"ru_direct"`
	BlockedVPN    bool              `json:"blocked_vpn"`
	SubUpdated    int64             `json:"sub_updated"`
	HWID          string            `json:"hwid"`
	TunAddr       int               `json:"tun_addr"`
	AutoStart     bool              `json:"connect_on_start"`
	BypassApps    []string          `json:"bypass_apps"`
	DirectSites   []string          `json:"direct_sites"` // sites that go around the VPN
	SeenVer       string            `json:"seen_version"` // last version whose what's new was shown
}

func LoadPrefs(dir string) *Prefs {
	p := &Prefs{path: filepath.Join(dir, "settings.json"), dir: dir}
	p.D = PrefsData{RuDirect: true, BlockedVPN: true, Names: map[string]string{}}
	if b, err := os.ReadFile(p.path); err == nil {
		_ = json.Unmarshal(b, &p.D)
	}
	if p.D.Names == nil {
		p.D.Names = map[string]string{}
	}
	return p
}

func (p *Prefs) Update(f func(d *PrefsData)) error {
	p.mu.Lock()
	defer p.mu.Unlock()
	next := p.D.clone()
	f(&next)
	b, err := json.MarshalIndent(next, "", "  ")
	if err != nil {
		return err
	}
	tmp := p.path + ".tmp"
	if err := os.WriteFile(tmp, b, 0600); err != nil {
		return err
	}
	if err := os.Rename(tmp, p.path); err != nil {
		_ = os.Remove(tmp)
		return err
	}
	p.D = next
	return nil
}

func (p *Prefs) Get() PrefsData {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.D.clone()
}

func (d PrefsData) clone() PrefsData {
	d.DirectSites = append([]string{}, d.DirectSites...)
	d.Subs = append([]string{}, d.Subs...)
	d.Off = append([]string{}, d.Off...)
	d.BypassApps = append([]string{}, d.BypassApps...)
	names := map[string]string{}
	for k, v := range d.Names {
		names[k] = v
	}
	d.Names = names
	infos := map[string]string{}
	for k, v := range d.Infos {
		infos[k] = v
	}
	d.Infos = infos
	reminded := map[string]string{}
	for k, v := range d.Reminded {
		reminded[k] = v
	}
	d.Reminded = reminded
	roles := map[string]string{}
	for k, v := range d.Roles {
		roles[k] = v
	}
	d.Roles = roles
	return d
}

func (p *Prefs) OffSet() map[string]bool {
	set := map[string]bool{}
	for _, n := range p.Get().Off {
		set[n] = true
	}
	return set
}

// Arrange applies the user's group choices and turned-off servers to a freshly parsed list.
func (p *Prefs) Arrange(list []*Server) []*Server {
	return ApplyOff(ApplyRoles(list, p.Get().Roles), p.OffSet())
}

func (p *Prefs) AddSub(u string, allowHTTP bool) (bool, error) {
	u = strings.TrimSpace(u)
	ok := false
	err := p.Update(func(d *PrefsData) {
		for _, x := range d.Subs {
			if x == u {
				return
			}
		}
		if allowHTTP {
			d.AllowHTTPSubs = true
		}
		d.Subs = append(d.Subs, u)
		d.SubUpdated = 0
		ok = true
	})
	return ok && err == nil, err
}

func (p *Prefs) RemoveSub(u string) error {
	err := p.Update(func(d *PrefsData) {
		var out []string
		for _, x := range d.Subs {
			if x != u {
				out = append(out, x)
			}
		}
		d.Subs = out
		delete(d.Names, u)
		delete(d.Infos, u)
		delete(d.Reminded, u)
		d.SubUpdated = 0
	})
	if err != nil {
		return err
	}
	_ = os.Remove(p.cachePath(u))
	return nil
}

func (p *Prefs) cachePath(u string) string {
	h := sha1.Sum([]byte(u))
	return filepath.Join(p.dir, "subs", hex.EncodeToString(h[:8])+".txt")
}

func (p *Prefs) Cache(u string) string {
	b, err := os.ReadFile(p.cachePath(u))
	if err != nil {
		return ""
	}
	return string(b)
}

func (p *Prefs) SetCache(u, body string) {
	_ = os.MkdirAll(filepath.Join(p.dir, "subs"), 0700)
	_ = os.WriteFile(p.cachePath(u), []byte(body), 0600)
}

func (p *Prefs) MarkUpdated() { p.Update(func(d *PrefsData) { d.SubUpdated = time.Now().Unix() }) }

func isHTTP(u string) bool {
	return isCleartextSub(u) || (len(u) >= 8 && strings.EqualFold(u[:8], "https://"))
}

func isCleartextSub(u string) bool {
	return len(u) >= 7 && strings.EqualFold(u[:7], "http://")
}

// SubLabel: the panel's profile-title, else the host, else the key type.
func (p *Prefs) SubLabel(u string) string {
	if n := p.Get().Names[u]; n != "" {
		return n
	}
	if isHTTP(u) {
		rest := u[strings.Index(u, "://")+3:]
		if i := strings.IndexAny(rest, "/?#"); i >= 0 {
			rest = rest[:i]
		}
		if i := strings.LastIndex(rest, "@"); i >= 0 {
			rest = rest[i+1:]
		}
		if rest != "" {
			return rest
		}
		return "Подписка"
	}
	if i := strings.Index(u, "://"); i > 0 {
		return "Ключ " + u[:i]
	}
	return "Ключ"
}

// CachedEntries: what is saved locally, without network.
func (p *Prefs) CachedEntries() []SubEntry {
	var out []SubEntry
	for _, u := range p.Get().Subs {
		e := SubEntry{URL: u, Name: p.SubLabel(u)}
		if isHTTP(u) {
			e.Body = p.Cache(u)
		} else {
			e.Body = u
		}
		if e.Body != "" {
			out = append(out, e)
		}
	}
	return out
}

// Hot status reads should not clone the subscription list, maps and routing rules.
func (p *Prefs) hasSubs() bool {
	p.mu.Lock()
	defer p.mu.Unlock()
	return len(p.D.Subs) > 0
}

func (p *Prefs) seenVersion() string {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.D.SeenVer
}
