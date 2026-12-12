package main

import "time"

type linkState int

const (
	linkUnknown linkState = iota
	linkOffline
	linkOnline
	secondaryURL = "https://cp.cloudflare.com/generate_204"
	numericURL   = "https://1.1.1.1/"
)

// Only a working domain counts as recovery. IP reachability alone is diagnostic.
func investigate(probe func(string) int, link linkState) (int, string) {
	if d := probe(secondaryURL); d > 0 {
		return d, "Основной контрольный сайт недоступен. Резервный отвечает через VPN"
	}
	if probe(numericURL) > 0 {
		return -1, "Запрос по IP прошёл, оба домена недоступны. Возможен сбой DNS или фильтрация сайтов"
	}
	if link == linkOffline {
		return -1, "Система не видит подключения к интернету"
	}
	if link == linkOnline {
		return -1, "Система видит интернет, но контрольные адреса через VPN недоступны. Возможен обрыв туннеля"
	}
	return -1, "Нет ответа через VPN. Система не подтвердила доступ в интернет"
}

func (c *Core) checkedDelay(cl *Clash, tag string, timeout int) int {
	network := networkID()
	if d := cl.Delay(tag, timeout); d > 0 {
		return d
	}
	return c.fallbackDelay(cl, tag, network)
}

func (c *Core) fallbackDelay(cl *Clash, tag, network string) int {
	if tag == "" || cl != c.cl() || network != networkID() {
		return -1
	}
	if !cl.Alive() {
		if cl == c.cl() && network == networkID() {
			c.log.Add("Диагностика VPN. Локальное ядро не отвечает")
		}
		return -1
	}
	d, msg := investigate(func(target string) int {
		return cl.delayURL(tag, target, 1800, 2300*time.Millisecond)
	}, physicalLink())
	if cl != c.cl() || network != networkID() {
		return -1
	}
	c.log.Add("Диагностика VPN. " + msg)
	return d
}
