package main

import (
	"errors"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"
)

type subRoutes struct {
	core       *Clash
	gen, port  int
	network    string
	restricted bool
	tags       []string
}

func (c *Core) subscriptionRoutes() subRoutes {
	c.mu.Lock()
	if c.state != StOn || c.clash == nil || c.speedPort <= 0 {
		c.mu.Unlock()
		return subRoutes{}
	}
	cl := c.clash
	r := subRoutes{core: cl, gen: c.gen, port: c.speedPort, restricted: c.activeGroup == GroupNameLTE}
	c.mu.Unlock()
	r.network = networkID()
	selected := cl.Now(Selector)
	current, group := selected, selected
	pin := c.prefs.Get().Pinned
	if selected == GroupNameRegular || selected == GroupNameLTE {
		current = cl.Now(group)
	} else {
		c.mu.Lock()
		s := c.byTag[current]
		c.mu.Unlock()
		if s == nil {
			return r
		}
		group = GroupNameRegular
		if s.Group == GroupLTE || (s.Both && (r.restricted || strings.HasPrefix(pin, "@lte:"))) {
			group = GroupNameLTE
		}
	}
	r.restricted = group == GroupNameLTE
	if current == "" {
		return r
	}
	r.tags = []string{current}
	skip := c.frozenNow()
	skip[current] = true
	members := cl.Members(group)
	c.mu.Lock()
	chosen := c.byTag[current]
	for _, tag := range members {
		s := c.byTag[tag]
		if s == nil || s.Group == GroupExcluded || (chosen != nil && chosen.inProfile(pin) && !s.inProfile(pin)) {
			skip[tag] = true
		}
	}
	c.mu.Unlock()
	for _, tag := range spares(members, cl.Delays(), skip) {
		r.tags = append(r.tags, tag)
		if len(r.tags) == 3 {
			break
		}
	}
	return r
}

func (r subRoutes) valid(c *Core) bool {
	if r.core == nil {
		return true
	}
	c.mu.Lock()
	ok := c.gen == r.gen && c.state == StOn && c.clash == r.core
	c.mu.Unlock()
	return ok && r.network == networkID()
}

type panelError int

func (e panelError) Error() string { return "HTTP " + strconv.Itoa(int(e)) }

func (c *Core) fetchRoutes(u string, r subRoutes) (string, string, string, error) {
	if r.core == nil || (isCleartextSub(u) && !r.restricted) {
		return c.fetch(u)
	}
	tags := r.tags
	if isCleartextSub(u) && len(tags) > 1 {
		tags = tags[:1]
	}
	if !r.restricted {
		tags = append([]string{""}, tags...)
	}
	last := errors.New("нет доступного маршрута подписки")
	for i, tag := range tags {
		if !r.valid(c) {
			break
		}
		client := *httpDirect
		if tag != "" {
			proxy := &url.URL{Scheme: "http", Host: "127.0.0.1:" + strconv.Itoa(r.port), User: url.UserPassword(tag, r.core.secret)}
			tr := &http.Transport{}
			if base, ok := httpDirect.Transport.(*http.Transport); ok {
				tr = base.Clone()
			}
			tr.Proxy = http.ProxyURL(proxy)
			tr.DisableKeepAlives = true
			client.Transport = tr
			client.Timeout = 12 * time.Second
		}
		body, title, info, err := c.fetchWith(u, client)
		if err == nil {
			var warnings []string
			if len(ParseSub(body, &warnings)) > 0 {
				if i > 0 {
					c.log.Add("Подписка получена через резервный маршрут VPN")
				}
				return body, title, info, nil
			}
			err = errors.New("нет серверов в ответе")
		}
		last = err
		var status panelError
		if errors.As(err, &status) {
			break
		}
	}
	return "", "", "", last
}

func (c *Core) refreshSubscriptions() {
	c.mu.Lock()
	g, on := c.gen, c.state == StOn
	c.mu.Unlock()
	if on {
		go c.checkSub(g)
	} else {
		c.Restart()
	}
}
