package cli

import (
	"errors"
	"os"
	"strings"
	"testing"

	"github.com/yorel-tech/muxon-core/clients/muxon"
)

const (
	vmUUID     = "22222222-2222-2222-2222-222222222222"
	policyUUID = "33333333-3333-3333-3333-333333333333"
)

func backupServer(t *testing.T) *fake {
	base := "/tenants/" + tenantID
	return newFake(t, map[string]string{
		"GET /info":                    `{"edition":"enterprise","capabilities":["data.backup"]}`,
		"GET " + base + "/datacenters": `{"total":1,"items":[{"id":"grant","datacenter":{"id":"dc","name":"east"}}]}`,
		"GET " + base + "/vms": `{"total":2,"items":[{"id":"old","name":"web","status":"DELETED"},
			{"id":"` + vmUUID + `","name":"web","status":"STOPPED"}]}`,
		"GET " + base + "/vms/" + vmUUID: `{"id":"` + vmUUID + `","name":"web","status":"STOPPED"}`,
		"GET " + base + "/backup-policies": `{"policies":[
			{"id":"` + policyUUID + `","name":"nightly","enabled":true,"schedule":{"kind":"DAILY","time":"02:00"}},
			{"id":"p2","name":"weekly","enabled":true,"schedule":{"kind":"WEEKLY","time":"03:00","days":["SUNDAY"]}},
			{"id":"p3","name":"paused","enabled":false,"schedule":{"kind":"HOURLY","everyHours":6}}],
			"defaultPolicyId":"` + policyUUID + `","allowNoPolicy":true,"maxManualBackups":5}`,
		"GET " + base + "/vms/" + vmUUID + "/backups": `{"status":"OVERDUE","policyName":"nightly","backups":[
			{"id":"b1","vmId":"` + vmUUID + `","kind":"MANUAL","status":"AVAILABLE","madeAt":"2026-12-30T02:00:00Z","note":"Before the update"}]}`,
		"PUT " + base + "/vms/" + vmUUID + "/backup-policy": `{}`,
		"POST " + base + "/vms/" + vmUUID + "/backups":      `{"backupId":"b2","jobId":"j"}`,
		"POST " + base + "/vms/" + vmUUID + "/restore":      `{"vmId":"` + vmUUID + `","jobId":"j"}`,
		"DELETE " + base + "/backups/b1":                    `{"backupId":"b1","jobId":"j"}`,
		"POST " + base + "/backups/b1/restore":              `{"vmId":"new","jobId":"j"}`,
		"GET " + base + "/deleted-vm-backups": `[{"vmId":"v","name":"shop","deletedAt":"2026-12-01T00:00:00Z",
			"backupsDeletedAt":"2026-12-31T00:00:00Z","backups":[{"id":"b9","vmId":"v","kind":"SCHEDULED","status":"AVAILABLE","madeAt":"2026-11-30T02:00:00Z"}]}]`,
		"GET " + base + "/jobs/j": `{"id":"j","status":"COMPLETED"}`,
	})
}

func TestBackupCommands(t *testing.T) {
	f := backupServer(t)
	base := "/tenants/" + tenantID
	for _, c := range []struct {
		args          []string
		request, body string
		want          []string
	}{
		{args: []string{"policies"}, want: []string{"nightly  daily 02:00", "yes", "sunday 03:00", "off"}},
		{args: []string{"list", "web"}, want: []string{"b1", "MANUAL", "Before the update", "OVERDUE"}},
		{args: []string{"deleted-vms"}, want: []string{"shop", "b9", "2026-12-31"}},
		{args: []string{"set-policy", "web", "nightly"}, request: "PUT " + base + "/vms/" + vmUUID + "/backup-policy",
			body: `{"policyId":"` + policyUUID + `"}`},
		{args: []string{"set-policy", "web", "--none"}, request: "PUT " + base + "/vms/" + vmUUID + "/backup-policy", body: `{"policyId":null}`},
		{args: []string{"create", "web", "--note", "Now", "--keep-days", "3"}, request: "POST " + base + "/vms/" + vmUUID + "/backups",
			body: `{"note":"Now","keepDays":3}`, want: []string{"b2"}},
		{args: []string{"delete", "b1"}, request: "DELETE " + base + "/backups/b1"},
		{args: []string{"restore", "b1", "--name", "copy", "--datacenter", "east", "--subnet", "sn", "--backup-policy", "nightly"},
			request: "POST " + base + "/backups/b1/restore",
			body:    `{"name":"copy","tenantDatacenterGrantId":"grant","nics":[{"subnetId":"sn"}],"backupPolicyId":"` + policyUUID + `","start":false}`,
			want:    []string{"VM new", "same host name"}},
		{args: []string{"restore-over", "web", "b1", "--confirm", "web"}, request: "POST " + base + "/vms/" + vmUUID + "/restore",
			body: `{"backupId":"b1","vmName":"web","backUpFirst":true}`},
	} {
		f.requests, f.bodies = nil, nil
		out, err := run(t, env(f), "", append([]string{"backup"}, c.args...)...)
		if err != nil {
			t.Fatalf("%v: %v", c.args, err)
		}
		for _, want := range c.want {
			if !strings.Contains(out, want) {
				t.Errorf("%v: %q is not in %q", c.args, want, out)
			}
		}
		if c.request == "" {
			continue
		}
		sent := ""
		for i, r := range f.requests {
			if r == c.request {
				sent = f.bodies[i]
			}
		}
		if sent != c.body {
			t.Errorf("%v sent %s, not %s; requests %v", c.args, sent, c.body, f.requests)
		}
	}
}

func TestRestoreOverNeedsTheName(t *testing.T) {
	for want, args := range map[string][]string{
		"--confirm web":    {},
		"nothing was rest": {"--confirm", "other"},
	} {
		f := backupServer(t)
		_, err := run(t, env(f), "web\n", append([]string{"backup", "restore-over", "web", "b1"}, args...)...)
		if err == nil || !strings.Contains(err.Error(), want) {
			t.Errorf("%v: %v", args, err)
		}
		for _, r := range f.requests {
			if strings.HasPrefix(r, "POST") {
				t.Errorf("sent %s", r)
			}
		}
	}
}

func TestIsTerminal(t *testing.T) {
	file, err := os.CreateTemp(t.TempDir(), "in")
	if err != nil {
		t.Fatal(err)
	}
	defer file.Close()
	if isTerminal(file) || isTerminal(strings.NewReader("")) {
		t.Error("neither a file nor a text can answer")
	}
}

func TestSetPolicyTakesOneChoice(t *testing.T) {
	f := backupServer(t)
	for _, args := range [][]string{{"web"}, {"web", "nightly", "--none"}} {
		if _, err := run(t, env(f), "", append([]string{"backup", "set-policy"}, args...)...); err == nil {
			t.Errorf("%v was accepted", args)
		}
	}
	if len(f.requests) != 0 {
		t.Errorf("requests %v", f.requests)
	}
}

func TestVMCreateWithBackupPolicy(t *testing.T) {
	f := backupServer(t)
	f.answers["POST /tenants/"+tenantID+"/vms"] = `{"id":"` + vmUUID + `","job":{"id":"j"}}`
	if _, err := run(t, env(f), "", "vm", "create", "web", "--datacenter", "east", "--backup-policy", "nightly"); err != nil {
		t.Fatal(err)
	}
	if all := strings.Join(f.bodies, ""); !strings.Contains(all, `"backup_policy_id":"`+policyUUID+`"`) {
		t.Errorf("bodies %s", all)
	}
}

func TestHeldRestoreIsAnError(t *testing.T) {
	f := backupServer(t)
	f.answers["POST /tenants/"+tenantID+"/backups/b1/restore"] = `{"approval":{"id":"a1","status":"WAITING","approver":"TENANT","reasons":["large"],"expiresAt":"2027-01-14T08:00:00Z"}}`
	_, err := run(t, env(f), "", "backup", "restore", "b1", "--name", "copy", "--datacenter", "east")
	var held *muxon.HeldError
	if !errors.As(err, &held) || held.RequestID != "a1" {
		t.Errorf("unexpected error %v", err)
	}
}

func TestBackupsInCore(t *testing.T) {
	f := newFake(t, map[string]string{"GET /info": `{"edition":"core","capabilities":[]}`})
	for _, args := range [][]string{{"policies"}, {"deleted-vms"}, {"list", vmUUID}, {"create", vmUUID}, {"delete", "b1"}} {
		if _, err := run(t, env(f), "", append([]string{"backup"}, args...)...); !errors.Is(err, muxon.ErrNoBackups) {
			t.Errorf("%v: %v", args, err)
		}
	}
	// In Enterprise, the same answer means that the VM is missing.
	f.answers["GET /info"] = `{"edition":"enterprise","capabilities":["data.backup"]}`
	if _, err := run(t, env(f), "", "backup", "list", vmUUID); err == nil || !strings.Contains(err.Error(), "404") {
		t.Errorf("unexpected error %v", err)
	}
}
