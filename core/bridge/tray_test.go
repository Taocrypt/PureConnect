package main

import (
	"slices"
	"testing"
)

func TestTrayPlanValidate(t *testing.T) {
	ok := TrayPlan{Exe: "/opt/pureconnect/pureconnect", Icon: "/opt/pureconnect/data/flutter_assets/assets/icon/a1.png"}
	if err := ok.validate(); err != nil {
		t.Fatal(err)
	}
	bad := []TrayPlan{
		{Exe: "/bin/sh", Icon: ok.Icon},
		{Exe: "pureconnect", Icon: ok.Icon},
		{Exe: ok.Exe, Icon: "/etc/passwd"},
		{Exe: ok.Exe, Icon: ok.Icon, Env: map[string]string{"LD_PRELOAD": "/tmp/x.so"}},
	}
	for i, p := range bad {
		if p.validate() == nil {
			t.Errorf("plan %d accepted", i)
		}
	}
	plan := RestorePlan{Tray: &bad[0]}
	if plan.validate() == nil {
		t.Error("restore plan with a bad tray accepted")
	}
}

func TestTrayTooltip(t *testing.T) {
	p := TrayPlan{Profile: "学校", Status: map[string]string{"connected": "已连接", "stopping": "正在断开"}}
	if got := p.tooltip("connected"); got != "PureConnect · 已连接 · 学校" {
		t.Fatalf("got %q", got)
	}
	if got := p.tooltip("stopping"); got != "PureConnect · 正在断开 · 学校" {
		t.Fatalf("got %q", got)
	}
	// Unknown / not yet known state: the connected label.
	if got := p.tooltip(""); got != "PureConnect · 已连接 · 学校" {
		t.Fatalf("got %q", got)
	}
}

func TestMergeEnv(t *testing.T) {
	got := mergeEnv([]string{"A=1", "DISPLAY=:9", "B=2"}, map[string]string{"DISPLAY": ":0"})
	slices.Sort(got)
	if !slices.Equal(got, []string{"A=1", "B=2", "DISPLAY=:0"}) {
		t.Fatalf("got %v", got)
	}
}

func TestTrayHelperArgs(t *testing.T) {
	if !isTrayHelper([]string{"--tray"}) || isTrayHelper([]string{"--tray", "x"}) || isTrayHelper(nil) {
		t.Fatal("isTrayHelper")
	}
}

// Without a tray plan nothing is started, and a re-attached UI's tray
// update is validated.
func TestHubTrayNeedsPlan(t *testing.T) {
	em := newEmitter(&syncBuf{})
	if _, err := em.hub.detach(testToken, &RestorePlan{}, true); err != nil {
		t.Fatal(err)
	}
	em.hub.primaryLeft()
	if em.hub.tray.Load() != nil {
		t.Fatal("tray started without a plan")
	}
	if _, err := em.hub.detach("", &RestorePlan{Tray: &TrayPlan{Exe: "/bin/sh", Icon: "/x.png"}}, false); err == nil {
		t.Fatal("bad tray from a re-attached UI accepted")
	}
}
