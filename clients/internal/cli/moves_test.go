package cli

import (
	"strings"
	"testing"
)

const nodeUUID = "55555555-5555-5555-5555-555555555555"

func movesServer(t *testing.T) *fake {
	tenant := "/tenants/" + tenantID
	vm := `{"id":"` + vmUUID + `","name":"web","status":"ACTIVE","tenant_datacenter_grant_id":"grant"}`
	move := func(state, more string) string {
		return `{"id":"m1","vmId":"` + vmUUID + `","vmName":"web","fromNode":{"id":"n1","name":"pve1"},"toNode":{"id":"` +
			nodeUUID + `","name":"pve2"},"state":"` + state + `"` + more + `}`
	}
	return newFake(t, map[string]string{
		"GET " + tenant + "/datacenters":     `{"total":1,"items":[{"id":"grant","datacenter":{"id":"dc","name":"east"}}]}`,
		"GET " + tenant + "/vms":             `{"total":1,"items":[` + vm + `]}`,
		"GET " + tenant + "/vms/" + vmUUID:   vm,
		"PATCH " + tenant + "/vms/" + vmUUID: vm,
		"GET /datacenters/dc/vms/" + vmUUID + "/move-targets": `{"state":"NOW","reasons":[],"currentNode":{"id":"n1","name":"pve1"},"recommendedNodeId":"` +
			nodeUUID + `","targets":[{"node":{"id":"` + nodeUUID + `","name":"pve2"},"reasons":[],"brokenPreferences":[]},
			{"node":{"id":"n3","name":"pve3"},"reasons":["Not enough memory."],"brokenPreferences":[]}]}`,
		"POST /datacenters/dc/vm-moves":           move("RUNNING", ""),
		"GET /datacenters/dc/vm-moves":            `{"items":[` + move("DONE", `,"progressPercentage":100`) + `]}`,
		"POST /datacenters/dc/vm-moves/m1/cancel": move("CANCELLED", ""),
	})
}

func TestMoveCommands(t *testing.T) {
	for _, c := range []struct {
		args          []string
		request, body string
		want          []string
	}{
		{args: []string{"move-targets", "web"}, want: []string{"pve2", "recommended", "pve3", "Not enough memory."}},
		{args: []string{"move", "web"}, request: "POST /datacenters/dc/vm-moves", body: `{"vmId":"` + vmUUID + `"}`,
			want: []string{"pve1", "pve2", "DONE", "100%"}},
		{args: []string{"move", "web", "--to", "pve2", "--wait=false"}, request: "POST /datacenters/dc/vm-moves",
			body: `{"vmId":"` + vmUUID + `","targetNodeId":"` + nodeUUID + `"}`, want: []string{"RUNNING"}},
		{args: []string{"moves", "--datacenter", "east"}, want: []string{"m1", "web", "DONE"}},
		{args: []string{"update", "web", "--move-while-running=false"}, request: "PATCH /tenants/" + tenantID + "/vms/" + vmUUID,
			body: `{"moveWhileRunning":false}`},
		{args: []string{"update", "web", "--description", "new"}, request: "PATCH /tenants/" + tenantID + "/vms/" + vmUUID,
			body: `{"description":"new"}`},
	} {
		f := movesServer(t)
		out, err := run(t, env(f), "", append([]string{"vm"}, c.args...)...)
		if err != nil {
			t.Fatalf("%v: %v", c.args, err)
		}
		for _, want := range c.want {
			if !strings.Contains(out, want) {
				t.Errorf("%v: %q is not in %q", c.args, want, out)
			}
		}
		if !strings.Contains(strings.Join(f.requests, "\n"), c.request) {
			t.Errorf("%v: %q was not sent: %v", c.args, c.request, f.requests)
		}
		if !strings.Contains(strings.Join(f.bodies, "\n"), c.body) {
			t.Errorf("%v: %s was not sent: %v", c.args, c.body, f.bodies)
		}
	}
}

func TestMoveWhenStoppedReturnsAtOnceAndIsCancelled(t *testing.T) {
	f := movesServer(t)
	waiting := strings.Replace(f.answers["POST /datacenters/dc/vm-moves"], "RUNNING", "WAITING", 1)
	f.answers["POST /datacenters/dc/vm-moves"] = waiting
	f.answers["GET /datacenters/dc/vm-moves"] = `{"items":[` + waiting + `]}`
	out, err := run(t, env(f), "", "vm", "move", "web", "--when-stopped")
	if err != nil || !strings.Contains(out, "next stopped") || !strings.Contains(strings.Join(f.bodies, ""), `"when":"WHEN_STOPPED"`) {
		t.Errorf("%v %q %v", err, out, f.bodies)
	}
	if out, err := run(t, env(f), "", "vm", "cancel-move", "web"); err != nil || !strings.Contains(out, "CANCELLED") {
		t.Errorf("%v %q", err, out)
	}
}

func TestMoveErrors(t *testing.T) {
	f := movesServer(t)
	f.answers["GET /datacenters/dc/vm-moves"] = strings.Replace(
		f.answers["GET /datacenters/dc/vm-moves"], `"DONE"`, `"FAILED","error":"the storage is full"`, 1)
	for want, args := range map[string][]string{
		"the storage is full": {"move", "web"},
		"there already":       {"move", "web", "--to", "pve1"},
		"no server named":     {"move", "web", "--to", "pve9"},
		"no move to cancel":   {"cancel-move", "web"},
		"at least one of":     {"update", "web"},
		"required flag":       {"moves"},
	} {
		if out, err := run(t, env(f), "", append([]string{"vm"}, args...)...); err == nil || !strings.Contains(err.Error(), want) {
			t.Errorf("%v: %v %q", args, err, out)
		}
	}
}

func noncompliantServer(t *testing.T) *fake {
	f := movesServer(t)
	f.answers["GET /datacenters/dc/noncompliant-vms"] = `{"items":[
		{"vmId":"` + vmUUID + `","vmName":"web","tenantName":"acme","node":{"id":"n1","name":"pve1"},"state":"NOT_COMPLIANT",
		 "rules":[{"kind":"CPU_TYPE","name":"fast","required":true}],"cause":"MOVED_OUTSIDE",
		 "outsideMove":{"id":"m0","vmId":"v","state":"DONE","cause":"OUTSIDE","requestedBy":"ann@pam"},
		 "fix":{"state":"WHEN_STOPPED","reasons":[],"targetNode":{"id":"n2","name":"pve2"}}},
		{"vmId":"v2","vmName":"db","tenantName":"acme","node":{"id":"n1","name":"pve1"},"state":"PREFERENCE_NOT_MET",
		 "rules":[{"kind":"GROUP","name":"apart","required":false}],"cause":"UNKNOWN",
		 "fix":{"state":"NEVER","reasons":["It has a snapshot."]}}]}`
	f.answers["POST /datacenters/dc/noncompliant-vms/fix"] = `{"items":[
		{"vmId":"` + vmUUID + `","move":{"id":"m1","vmId":"` + vmUUID + `","vmName":"web","state":"RUNNING"}},
		{"vmId":"v2","error":"It has a snapshot."}]}`
	return f
}

func TestNoncompliantVMs(t *testing.T) {
	f := noncompliantServer(t)
	out, err := run(t, env(f), "", "vm", "noncompliant", "--datacenter", "east")
	if err != nil {
		t.Fatal(err)
	}
	for _, want := range []string{"cpu type fast", "moved outside by ann@pam", "to pve2 when it is stopped", "no: It has a snapshot."} {
		if !strings.Contains(out, want) {
			t.Errorf("%q is not in %q", want, out)
		}
	}
}

func TestFixVMs(t *testing.T) {
	for _, args := range [][]string{{"web", "db"}, {"--all"}} {
		f := noncompliantServer(t)
		out, err := run(t, env(f), "", append([]string{"vm", "fix", "--datacenter", "east"}, args...)...)
		if err == nil || !strings.Contains(err.Error(), "db: It has a snapshot.") {
			t.Errorf("%v: %v", args, err)
		}
		if !strings.Contains(out, "DONE") || !strings.Contains(strings.Join(f.bodies, ""), `{"vmIds":["`+vmUUID+`","v2"]}`) {
			t.Errorf("%v: %q %v", args, out, f.bodies)
		}
	}
	for want, args := range map[string][]string{
		"use --all": {}, "name the VMs": {"web", "--all"}, "no VM that breaks a rule named": {"other"},
	} {
		f := noncompliantServer(t)
		if _, err := run(t, env(f), "", append([]string{"vm", "fix", "--datacenter", "east"}, args...)...); err == nil || !strings.Contains(err.Error(), want) {
			t.Errorf("%v: %v", args, err)
		}
	}
}

func TestVMCreateWithTheMark(t *testing.T) {
	for _, c := range []struct {
		args []string
		sent bool
	}{{[]string{"--move-while-running=false"}, true}, {nil, false}} {
		f := placementServer(t)
		if _, err := run(t, env(f), "", append([]string{"vm", "create", "db", "--datacenter", "east"}, c.args...)...); err != nil {
			t.Fatal(err)
		}
		if got := strings.Contains(strings.Join(f.bodies, ""), `"moveWhileRunning":false`); got != c.sent {
			t.Errorf("%v: %v", c.args, f.bodies)
		}
	}
}
