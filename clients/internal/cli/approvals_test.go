package cli

import (
	"encoding/json"
	"errors"
	"strings"
	"testing"

	"github.com/yorel-tech/muxon-core/clients/muxon"
)

const waiting = `{"id":"a1","tenantName":"dev","kind":"VM_CREATE","status":"WAITING","approver":"TENANT","requester":"Alex",
	"targetName":"web","vms":[{"name":"web","after":{"cpus":16,"memoryMb":4096,"storageMb":20480},"template":"Windows"}],
	"monthlyCost":180,"currency":"EUR","reasons":["16 vCPUs, more than 8 need approval"],"note":"For the shop",
	"createdAt":"2026-12-31T08:00:00Z","expiresAt":"2027-01-14T08:00:00Z"}`

func TestVMCreateReportsAHeldRequest(t *testing.T) {
	base := "/tenants/" + tenantID
	f := newFake(t, map[string]string{
		"GET " + base + "/datacenters": `{"total":1,"items":[{"id":"grant","datacenter":{"id":"dc","name":"east"}}]}`,
		"POST " + base + "/vms": `{"approval":{"id":"a1","status":"WAITING","approver":"PLATFORM",
			"reasons":["16 vCPUs, more than 8 need approval"],"expiresAt":"2027-01-14T08:00:00Z"}}`,
	})
	_, err := run(t, env(f), "", "vm", "create", "web", "--datacenter", "east", "--cpus", "16", "--approval-note", "For the shop")
	var held *muxon.HeldError
	if !errors.As(err, &held) || held.RequestID != "a1" {
		t.Fatalf("unexpected error %v", err)
	}
	for _, want := range []string{"a1", "a platform administrator", "more than 8 need approval", "2027-01-14"} {
		if !strings.Contains(err.Error(), want) {
			t.Errorf("%q does not name %q", err, want)
		}
	}
	// It neither waits for a job nor reads a VM.
	if last := len(f.requests) - 1; f.requests[last] != "POST "+base+"/vms" || !strings.Contains(f.bodies[last], `"approval_note":"For the shop"`) {
		t.Errorf("requests %v %v", f.requests, f.bodies)
	}
}

func TestApprovalCommands(t *testing.T) {
	base := "/tenants/" + tenantID + "/approval-requests"
	approved := strings.Replace(waiting, `"WAITING"`, `"APPROVED","result":{"vmIds":["vm1"],"jobIds":["j1"]}`, 1)
	rejected := strings.Replace(waiting, `"WAITING"`, `"REJECTED","decidedBy":"Kim","decisionReason":"Too large"`, 1)
	f := newFake(t, map[string]string{
		"GET " + base:                        `{"items":[` + waiting + `],"total":1}`,
		"GET " + base + "/a1":                waiting,
		"POST " + base + "/a1/approve":       approved,
		"POST " + base + "/a1/reject":        rejected,
		"POST " + base + "/a1/cancel":        strings.Replace(waiting, "WAITING", "CANCELLED", 1),
		"GET /approval-requests":             `{"items":[` + waiting + `],"total":1}`,
		"POST /approval-requests/a1/approve": approved,
	})
	for _, c := range []struct {
		args    []string
		request string
		want    []string
	}{
		{[]string{"list", "--mine", "--status", "waiting"}, "GET " + base, []string{"a1", "Alex", "WAITING"}},
		{[]string{"list", "--all-tenants"}, "GET /approval-requests", []string{"dev"}},
		{[]string{"get", "a1"}, "GET " + base + "/a1", []string{"16 vCPUs, 4096 MB memory", "Windows", "180.00 EUR", "For the shop"}},
		{[]string{"approve", "a1"}, "POST " + base + "/a1/approve", []string{"APPROVED", "VM ID: vm1"}},
		{[]string{"approve", "a1", "--all-tenants"}, "POST /approval-requests/a1/approve", []string{"APPROVED"}},
		{[]string{"reject", "a1", "--reason", "Too large"}, "POST " + base + "/a1/reject", []string{"REJECTED", "Kim", "Too large"}},
		{[]string{"cancel", "a1"}, "POST " + base + "/a1/cancel", []string{"CANCELLED"}},
	} {
		out, err := run(t, env(f), "", append([]string{"approval"}, c.args...)...)
		if err != nil {
			t.Fatalf("%v: %v", c.args, err)
		}
		if got := f.requests[len(f.requests)-1]; got != c.request {
			t.Errorf("%v sent %s", c.args, got)
		}
		for _, want := range c.want {
			if !strings.Contains(out, want) {
				t.Errorf("%v: %q is not in %q", c.args, want, out)
			}
		}
		if c.args[0] == "reject" && f.bodies[len(f.bodies)-1] != `{"reason":"Too large"}` {
			t.Errorf("body %s", f.bodies[len(f.bodies)-1])
		}
	}

	out, err := run(t, env(f), "", "approval", "get", "a1", "-o", "json")
	var r muxon.ApprovalRequest
	if err != nil || json.Unmarshal([]byte(out), &r) != nil || r.VMs[0].After.CPUs != 16 {
		t.Errorf("%q %v", out, err)
	}
	for want, args := range map[string][]string{
		"required flag":         {"reject", "a1"},
		"without --all-tenants": {"cancel", "a1", "--all-tenants"},
		"404":                   {"approve", "gone"},
	} {
		if _, err := run(t, env(f), "", append([]string{"approval"}, args...)...); err == nil || !strings.Contains(err.Error(), want) {
			t.Errorf("%v: %v", args, err)
		}
	}
}
