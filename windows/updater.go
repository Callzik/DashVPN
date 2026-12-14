package main

import (
	"archive/zip"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"
)

const versionURL = "https://raw.githubusercontent.com/Callzik/DashVPN/main/version.json"

// versionAPI serves the same files from api.github.com, for providers that block raw.githubusercontent.com.
const versionAPI = "https://api.github.com/repos/Callzik/DashVPN/contents/version.json"

// Updater checks GitHub for a newer Windows build and swaps Dash.exe in place.
type Updater struct {
	mu                      sync.Mutex
	beta, checking, checked bool
	log                     *Log
	dir                     string
	newVer                  string
	url                     string
	sha                     string // lowercase hex SHA-256 of the zip from version.json, empty if not published
	progress                int    // -1 idle, 0..100 downloading, 101 restarting
	err                     string
	// restart is set by main: stops the VPN, starts the new exe and exits
	restart func(exe string)
}

type UpdateView struct {
	Beta     bool   `json:"beta"`
	Checking bool   `json:"checking"`
	Checked  bool   `json:"checked"`
	Version  string `json:"version"`
	Progress int    `json:"progress"`
	Error    string `json:"error"`
}

func NewUpdater(dir string, log *Log) *Updater {
	return &Updater{dir: dir, log: log, progress: -1, beta: strings.Contains(Version, "-beta.")}
}

func (u *Updater) View() UpdateView {
	u.mu.Lock()
	defer u.mu.Unlock()
	return UpdateView{Beta: u.beta, Checking: u.checking, Checked: u.checked, Version: u.newVer, Progress: u.progress, Error: u.err}
}

// newer reports whether dotted version a > b.
func newer(a, b string) bool {
	av, an, ab := strings.Cut(a, "-beta.")
	bv, bn, bb := strings.Cut(b, "-beta.")
	pa, pb := strings.Split(av, "."), strings.Split(bv, ".")
	for i := 0; i < len(pa) || i < len(pb); i++ {
		var x, y int
		if i < len(pa) {
			x, _ = strconv.Atoi(pa[i])
		}
		if i < len(pb) {
			y, _ = strconv.Atoi(pb[i])
		}
		if x != y {
			return x > y
		}
	}
	if ab != bb {
		return !ab
	}
	ai, _ := strconv.Atoi(an)
	bi, _ := strconv.Atoi(bn)
	return ai > bi
}

// getSmall fetches a small text file (version.json and its signature).
func getSmall(cl *http.Client, url string) ([]byte, error) {
	req, err := http.NewRequest("GET", url, nil)
	if err != nil {
		return nil, err
	}
	req.Header.Set("User-Agent", "Dash")
	if strings.HasPrefix(url, "https://api.github.com/") {
		req.Header.Set("Accept", "application/vnd.github.raw")
	}
	resp, err := cl.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 {
		return nil, errors.New(resp.Status)
	}
	return io.ReadAll(io.LimitReader(resp.Body, 64<<10))
}

// Only Settings initiates a check. Both channels require a signed manifest.
func (u *Updater) Check(beta bool) {
	u.mu.Lock()
	if u.checking || u.progress >= 0 {
		u.mu.Unlock()
		return
	}
	u.beta, u.checking, u.checked = beta, true, false
	u.newVer, u.url, u.sha, u.err = "", "", "", ""
	u.mu.Unlock()
	go func() {
		cl := &http.Client{Timeout: 20 * time.Second}
		raw, api := versionURL, versionAPI
		if beta {
			raw = strings.Replace(raw, "/main/version.json", "/beta/beta.json", 1)
			api = strings.Replace(api, "/version.json", "/beta.json?ref=beta", 1)
		}
		var result releaseInfo
		var err error
		for _, base := range []string{raw, api} {
			result, err = readUpdate(cl, base, beta)
			if err == nil {
				break
			}
		}
		u.mu.Lock()
		defer u.mu.Unlock()
		u.checking = false
		if err != nil {
			u.log.Add("Проверка обновлений: " + err.Error())
			u.err = "Не удалось проверить обновления"
			return
		}
		u.checked = true
		if newer(result.Version, Version) {
			u.newVer, u.url, u.sha = result.Version, result.URL, result.SHA256
		}
	}()
}

type releaseInfo struct {
	Version string `json:"version"`
	URL     string `json:"url"`
	SHA256  string `json:"sha256"`
}

func readUpdate(cl *http.Client, base string, beta bool) (releaseInfo, error) {
	var v struct {
		Channel string      `json:"channel"`
		Windows releaseInfo `json:"windows"`
	}
	body, err := getSmall(cl, base)
	if err != nil {
		return releaseInfo{}, err
	}
	sig, err := getSmall(cl, strings.Replace(base, ".json", ".json.sig", 1))
	if err != nil {
		return releaseInfo{}, err
	}
	if err = verifyManifest(body, sig); err != nil {
		return releaseInfo{}, err
	}
	if err = json.Unmarshal(body, &v); err != nil {
		return releaseInfo{}, err
	}
	w := v.Windows
	w.SHA256 = strings.ToLower(strings.TrimSpace(w.SHA256))
	hash, err := hex.DecodeString(w.SHA256)
	if (v.Channel == "beta") != beta || strings.Contains(w.Version, "-beta.") != beta || err != nil || len(hash) != sha256.Size ||
		!strings.HasPrefix(w.URL, "https://github.com/Callzik/DashVPN/releases/download/") {
		return releaseInfo{}, errors.New("неверный канал или манифест")
	}
	return w, nil
}

type progressWriter struct {
	u           *Updater
	done, total int64
}

func (p *progressWriter) Write(b []byte) (int, error) {
	p.done += int64(len(b))
	if p.total > 0 {
		p.u.mu.Lock()
		p.u.progress = int(p.done * 100 / p.total)
		p.u.mu.Unlock()
	}
	return len(b), nil
}

// Install downloads the zip, extracts Dash.exe next to the running one and restarts into it.
func (u *Updater) Install() {
	u.mu.Lock()
	if u.progress >= 0 || u.url == "" {
		u.mu.Unlock()
		return
	}
	url, sha, ver := u.url, u.sha, u.newVer
	u.progress, u.err = 0, ""
	u.mu.Unlock()
	go func() {
		exe, err := u.fetch(url, sha)
		if err != nil {
			u.log.Add("Обновление не удалось: " + err.Error())
			u.mu.Lock()
			u.progress, u.err = -1, "Не удалось загрузить обновление"
			u.mu.Unlock()
			return
		}
		u.log.Add("Установка версии " + ver)
		u.mu.Lock()
		u.progress = 101
		u.mu.Unlock()
		if u.restart != nil {
			u.restart(exe)
		}
	}()
}

func (u *Updater) fetch(url, sha string) (string, error) {
	dir := filepath.Join(u.dir, "update")
	_ = os.RemoveAll(dir)
	if err := os.MkdirAll(dir, 0700); err != nil {
		return "", err
	}
	cl := &http.Client{Timeout: 10 * time.Minute}
	resp, err := cl.Get(url)
	if err != nil {
		return "", errors.New("нет связи с GitHub")
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 {
		return "", errors.New("GitHub ответил " + resp.Status)
	}
	zpath := filepath.Join(dir, "update.zip")
	f, err := os.Create(zpath)
	if err != nil {
		return "", err
	}
	h := sha256.New()
	_, err = io.Copy(io.MultiWriter(f, h, &progressWriter{u: u, total: resp.ContentLength}), resp.Body)
	f.Close()
	if err != nil {
		return "", errors.New("загрузка прервалась")
	}
	if sha != "" && hex.EncodeToString(h.Sum(nil)) != sha {
		return "", errors.New("SHA-256 архива не совпал")
	}
	zr, err := zip.OpenReader(zpath)
	if err != nil {
		return "", errors.New("архив повреждён")
	}
	defer zr.Close()
	for _, e := range zr.File {
		if strings.EqualFold(filepath.Base(e.Name), "Dash.exe") {
			src, err := e.Open()
			if err != nil {
				return "", err
			}
			out := filepath.Join(dir, "Dash.exe")
			dst, err := os.Create(out)
			if err != nil {
				src.Close()
				return "", err
			}
			_, err = io.Copy(dst, src)
			src.Close()
			dst.Close()
			if err != nil {
				return "", err
			}
			if st, _ := os.Stat(out); st == nil || st.Size() < 5<<20 {
				return "", errors.New("в архиве неполный Dash.exe")
			}
			return out, nil
		}
	}
	return "", errors.New("в архиве нет Dash.exe")
}

func (u *Updater) fail(msg string) {
	u.mu.Lock()
	u.progress, u.err = -1, msg
	u.mu.Unlock()
}
