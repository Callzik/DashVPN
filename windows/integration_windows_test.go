package main

import (
	"path/filepath"
	"strings"
	"testing"

	"golang.org/x/sys/windows"
)

func TestAutostartUsesCurrentUserAndProgramFiles(t *testing.T) {
	sid, err := userSID()
	if err != nil {
		t.Fatal(err)
	}
	if taskName() != `\Dash\Autostart-`+sid.String() {
		t.Fatal("incorrect task name")
	}
	pf, err := windows.KnownFolderPath(windows.FOLDERID_ProgramFiles, 0)
	if err != nil {
		t.Fatal(err)
	}
	if !samePath(installedExe(), filepath.Join(pf, "Dash", "Dash.exe")) {
		t.Fatal("unexpected task target")
	}
}

func TestConnectedTrayTooltip(t *testing.T) {
	var icon notifyIconData
	copyUTF16(icon.SzTip[:], tipText(StateView{State: StOn, Server: "Москва"}))
	if got := windows.UTF16ToString(icon.SzTip[:]); !strings.Contains(got, "Москва") {
		t.Fatal(got)
	}
}
