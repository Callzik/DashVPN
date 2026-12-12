//go:build windows

package main

import (
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"sort"
	"strings"
	"syscall"
	"unsafe"

	"golang.org/x/sys/windows"
	"golang.org/x/sys/windows/registry"
)

const (
	singBoxExe = "sing-box.exe"
	xrayExe    = "xray.exe"
)

func bypassProcs() []string { return []string{"xray.exe", "Dash.exe"} }

func hideWindow(cmd *exec.Cmd) {
	cmd.SysProcAttr = &syscall.SysProcAttr{HideWindow: true, CreationFlags: 0x08000000} // CREATE_NO_WINDOW
}

func afterStart(cmd *exec.Cmd) { attachToJob(cmd) }

func killProc(cmd *exec.Cmd) {
	if cmd != nil && cmd.Process != nil {
		_ = cmd.Process.Kill()
	}
}

func machineID() string {
	k, err := registry.OpenKey(registry.LOCAL_MACHINE, `SOFTWARE\Microsoft\Cryptography`, registry.QUERY_VALUE|registry.WOW64_64KEY)
	if err != nil {
		return ""
	}
	defer k.Close()
	v, _, err := k.GetStringValue("MachineGuid")
	if err != nil {
		return ""
	}
	return strings.ReplaceAll(strings.ToLower(v), "-", "")
}

func osVersion() string {
	v := windows.RtlGetVersion()
	return itoa(int(v.MajorVersion)) + "." + itoa(int(v.MinorVersion)) + "." + itoa(int(v.BuildNumber))
}

func deviceModel() string {
	h, _ := os.Hostname()
	if h == "" {
		return "Windows PC"
	}
	return h
}

// system and own processes that make no sense to exclude from the VPN
var skipProcs = map[string]bool{"system": true, "[system process]": true, "registry": true, "smss.exe": true, "csrss.exe": true,
	"wininit.exe": true, "services.exe": true, "lsass.exe": true, "winlogon.exe": true, "svchost.exe": true, "dwm.exe": true,
	"fontdrvhost.exe": true, "conhost.exe": true, "sihost.exe": true, "runtimebroker.exe": true, "dash.exe": true,
	"sing-box.exe": true, "xray.exe": true, "msedgewebview2.exe": true, "explorer.exe": true, "taskhostw.exe": true,
	"ctfmon.exe": true, "dllhost.exe": true, "searchhost.exe": true, "startmenuexperiencehost.exe": true,
	"shellexperiencehost.exe": true, "textinputhost.exe": true, "lsaiso.exe": true, "memory compression": true,
	"spoolsv.exe": true, "wudfhost.exe": true, "audiodg.exe": true, "securityhealthservice.exe": true,
	"smartscreen.exe": true, "searchindexer.exe": true, "wmiprvse.exe": true, "applicationframehost.exe": true,
	"systemsettings.exe": true, "lockapp.exe": true, "useroobebroker.exe": true, "dashost.exe": true, "msmpeng.exe": true,
	"nissrv.exe": true, "sgrmbroker.exe": true, "mpdefendercoreservice.exe": true, "securityhealthsystray.exe": true}

// runningApps lists exe names of running processes (unique, sorted), without system ones.
func runningApps() []string {
	snap, err := windows.CreateToolhelp32Snapshot(windows.TH32CS_SNAPPROCESS, 0)
	if err != nil {
		return nil
	}
	defer windows.CloseHandle(snap)
	var e windows.ProcessEntry32
	e.Size = uint32(unsafe.Sizeof(e))
	seen := map[string]bool{}
	var out []string
	for err = windows.Process32First(snap, &e); err == nil; err = windows.Process32Next(snap, &e) {
		name := windows.UTF16ToString(e.ExeFile[:])
		low := strings.ToLower(name)
		if name == "" || skipProcs[low] || seen[low] || !strings.HasSuffix(low, ".exe") {
			continue
		}
		seen[low] = true
		out = append(out, name)
	}
	sort.Slice(out, func(i, j int) bool { return strings.ToLower(out[i]) < strings.ToLower(out[j]) })
	return out
}

// swapExe puts the downloaded build in place of the running Dash.exe (a running exe can be renamed, not overwritten).
func swapExe(newExe string) (string, error) {
	self, err := os.Executable()
	if err != nil {
		return "", err
	}
	old := self + ".old"
	_ = os.Remove(old)
	if err := os.Rename(self, old); err != nil {
		return "", err
	}
	if err := copyFile(newExe, self); err != nil {
		_ = os.Remove(self)
		_ = os.Rename(old, self)
		return "", err
	}
	return self, nil
}

func copyFile(src, dst string) error {
	in, err := os.Open(src)
	if err != nil {
		return err
	}
	defer in.Close()
	out, err := os.OpenFile(dst, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0755)
	if err != nil {
		return err
	}
	if _, err := io.Copy(out, in); err != nil {
		out.Close()
		return err
	}
	return out.Close()
}

// cleanupOldExe removes the previous build left after an update.
func cleanupOldExe() {
	if self, err := os.Executable(); err == nil {
		_ = os.Remove(self + ".old")
		_ = os.RemoveAll(filepath.Join(dataRoot(), "update"))
	}
}

// waitPid waits (up to 20 s) for the previous Dash to exit after an update.
func waitPid(pid int) {
	h, err := windows.OpenProcess(windows.SYNCHRONIZE, false, uint32(pid))
	if err != nil {
		return
	}
	defer windows.CloseHandle(h)
	_, _ = windows.WaitForSingleObject(h, 20000)
}

// Do not guess the physical connection when there are multiple active gateways.
func networkID() string {
	id, _, _ := physicalAdapter()
	return id
}

func physicalAdapter() (string, uint32, bool) {
	size := uint32(16 * 1024)
	for attempt := 0; attempt < 3; attempt++ {
		buf := make([]byte, size)
		first := (*windows.IpAdapterAddresses)(unsafe.Pointer(&buf[0]))
		err := windows.GetAdaptersAddresses(windows.AF_UNSPEC, windows.GAA_FLAG_INCLUDE_GATEWAYS, 0, first, &size)
		if err == windows.ERROR_BUFFER_OVERFLOW {
			continue
		}
		if err != nil {
			return "", 0, false
		}
		id := ""
		var index uint32
		for a := first; a != nil; a = a.Next {
			if a.OperStatus != windows.IfOperStatusUp || a.FirstGatewayAddress == nil || a.IfType == windows.IF_TYPE_SOFTWARE_LOOPBACK || windows.UTF16PtrToString(a.FriendlyName) == "Dash" {
				continue
			}
			if a.NetworkGuid == (windows.GUID{}) || id != "" {
				return "", 0, false
			}
			id = a.NetworkGuid.String()
			index = a.IfIndex
			if index == 0 {
				index = a.Ipv6IfIndex
			}
		}
		return id, index, id == ""
	}
	return "", 0, false
}

var getInterfaceHint = windows.NewLazySystemDLL("iphlpapi.dll").NewProc("GetNetworkConnectivityHintForInterface")

// Query the OS hint for the physical adapter only. Missing APIs, ambiguous
// adapters and a local-only hint are not proof that the internet is down.
func physicalLink() linkState {
	_, index, noGateway := physicalAdapter()
	if noGateway {
		return linkOffline
	}
	if index == 0 || getInterfaceHint.Find() != nil {
		return linkUnknown
	}
	// NL_NETWORK_CONNECTIVITY_HINT (nldef.h)
	var hint struct {
		Level, Cost                uint32
		Approaching, Over, Roaming byte
	}
	status, _, _ := getInterfaceHint.Call(uintptr(index), uintptr(unsafe.Pointer(&hint)))
	if status == 0 {
		switch hint.Level {
		case 1:
			return linkOffline
		case 3:
			return linkOnline
		}
	}
	return linkUnknown
}
