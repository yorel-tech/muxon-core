package cli

import (
	"strings"
	"testing"
)

const groupUUID = "44444444-4444-4444-4444-444444444444"

func placementServer(t *testing.T) *fake {
	base := "/tenants/" + tenantID
	groups := base + "/datacenters/dc/placement-groups"
	db := `{"id":"` + groupUUID + `","name":"db","rule":"APART","strength":"REQUIRED","state":"NOT_MET","vms":[{"id":"a","name":"db1"},{"id":"b","name":"db2"}]}`
	vm := `{"id":"` + vmUUID + `","name":"web","status":"ACTIVE","tenant_datacenter_grant_id":"grant","placement_group":{"id":"` + groupUUID + `","name":"db"},"devices":[` +
		`{"slot":0,"type":"gpu","kind":"PCI"},{"slot":2,"type":"key","kind":"USB","state":"adding"},{"slot":3,"type":"gpu","kind":"PCI"}]}`
	return newFake(t, map[string]string{
		"GET " + base + "/datacenters":                          `{"total":1,"items":[{"id":"grant","datacenter":{"id":"dc","name":"east"}}]}`,
		"GET " + base + "/vms":                                  `{"total":1,"items":[` + vm + `]}`,
		"GET " + base + "/vms/" + vmUUID:                        vm,
		"POST " + base + "/vms":                                 `{"id":"` + vmUUID + `","job":{"id":"j"}}`,
		"GET " + base + "/jobs/j":                               `{"id":"j","status":"COMPLETED"}`,
		"GET " + groups:                                         `[` + db + `]`,
		"POST " + groups:                                        db,
		"GET " + groups + "/" + groupUUID:                       db,
		"PUT " + groups + "/" + groupUUID:                       db,
		"DELETE " + groups + "/" + groupUUID:                    ``,
		"PUT " + groups + "/" + groupUUID + "/vms/" + vmUUID:    db,
		"DELETE " + groups + "/" + groupUUID + "/vms/" + vmUUID: db,
	})
}

func TestPlacementGroupCommands(t *testing.T) {
	f := placementServer(t)
	groups := "/tenants/" + tenantID + "/datacenters/dc/placement-groups"
	one := groups + "/" + groupUUID
	for _, c := range []struct {
		args          []string
		request, body string
		want          []string
	}{
		{args: []string{"list"}, want: []string{"db", "apart", "required", "NOT_MET", "db1,db2"}},
		{args: []string{"create", "db", "--apart", "--required"}, request: "POST " + groups,
			body: `{"name":"db","rule":"APART","strength":"REQUIRED"}`},
		{args: []string{"create", "db", "--together"}, request: "POST " + groups, body: `{"name":"db","rule":"TOGETHER"}`},
		{args: []string{"update", "db", "--required=false"}, request: "PUT " + one,
			body: `{"name":"db","rule":"APART","strength":"PREFERRED"}`},
		{args: []string{"update", "db", "--name", "data"}, request: "PUT " + one,
			body: `{"name":"data","rule":"APART","strength":"REQUIRED"}`},
		{args: []string{"delete", "db"}, request: "DELETE " + one},
		{args: []string{"add-vm", "db", "web"}, request: "PUT " + one + "/vms/" + vmUUID},
		{args: []string{"remove-vm", "web"}, request: "DELETE " + one + "/vms/" + vmUUID},
	} {
		f.requests, f.bodies = nil, nil
		out, err := run(t, env(f), "", append([]string{"placement-group", "--datacenter", "east"}, c.args...)...)
		if err != nil {
			t.Fatalf("%v: %v", c.args, err)
		}
		for _, want := range c.want {
			if !strings.Contains(out, want) {
				t.Errorf("%v: %q is not in %q", c.args, want, out)
			}
		}
		if c.request != "" && !strings.Contains(strings.Join(f.requests, "\n"), c.request) {
			t.Errorf("%v: %q was not sent: %v", c.args, c.request, f.requests)
		}
		if !strings.Contains(strings.Join(f.bodies, "\n"), c.body) {
			t.Errorf("%v: %s was not sent: %v", c.args, c.body, f.bodies)
		}
	}
	for _, args := range [][]string{{"create", "db"}, {"create", "db", "--apart", "--together"}} {
		if _, err := run(t, env(f), "", append([]string{"placement-group", "--datacenter", "east"}, args...)...); err == nil {
			t.Errorf("%v was accepted", args)
		}
	}
}

func TestVMCreateWithPlacement(t *testing.T) {
	f := placementServer(t)
	if _, err := run(t, env(f), "", "vm", "create", "ai", "--datacenter", "east", "--placement-group", "db",
		"--cpu-type", "v3", "--device", "gpu", "--device", "nvme:2"); err != nil {
		t.Fatal(err)
	}
	all := strings.Join(f.bodies, "")
	for _, want := range []string{`"placement_group_id":"` + groupUUID + `"`, `"cpuType":"v3"`,
		`"devices":[{"type":"gpu","count":1},{"type":"nvme","count":2}]`} {
		if !strings.Contains(all, want) {
			t.Errorf("%s is not in %s", want, all)
		}
	}
}

func TestParseDevice(t *testing.T) {
	for _, value := range []string{"", ":2", "gpu:", "gpu:0", "gpu:x"} {
		if _, err := parseDevice(value); err == nil {
			t.Errorf("%q was accepted", value)
		}
	}
}

func TestVMDeviceCommands(t *testing.T) {
	f := placementServer(t)
	devices := "/tenants/" + tenantID + "/vms/" + vmUUID + "/devices"
	f.answers["POST "+devices] = `{"operation_id":"j"}`
	f.answers["DELETE "+devices+"/2"] = `{"operation_id":"j"}`
	out, err := run(t, env(f), "", "vm", "devices", "web")
	if err != nil {
		t.Fatal(err)
	}
	for _, want := range []string{"gpu", "pci", "key", "usb", "adding"} {
		if !strings.Contains(out, want) {
			t.Errorf("%q is not in %q", want, out)
		}
	}
	for _, c := range []struct {
		args          []string
		request, body string
	}{
		{[]string{"add-device", "web", "key"}, "POST " + devices, `{"type":"key"}`},
		{[]string{"add-device", "web", "key", "--approval-note", "For ERP"}, "POST " + devices, `{"type":"key","approvalNote":"For ERP"}`},
		{[]string{"remove-device", "web", "key"}, "DELETE " + devices + "/2", ""},
		{[]string{"remove-device", "web", "2"}, "DELETE " + devices + "/2", ""},
	} {
		f.requests, f.bodies = nil, nil
		if _, err := run(t, env(f), "", append([]string{"vm"}, c.args...)...); err != nil {
			t.Fatalf("%v: %v", c.args, err)
		}
		all := strings.Join(f.requests, "\n")
		if !strings.Contains(all, c.request) || !strings.Contains(all, "/jobs/j") {
			t.Errorf("%v: %q and the job were not asked for: %v", c.args, c.request, f.requests)
		}
		if !strings.Contains(strings.Join(f.bodies, "\n"), c.body) {
			t.Errorf("%v: %s was not sent: %v", c.args, c.body, f.bodies)
		}
	}
	for ref, want := range map[string]string{"gpu": "give the slot", "nvme": "has no device"} {
		if _, err := run(t, env(f), "", "vm", "remove-device", "web", ref); err == nil || !strings.Contains(err.Error(), want) {
			t.Errorf("%s: %v", ref, err)
		}
	}
	f.answers["POST "+devices] = `{"approval":{"id":"a1","approver":"TENANT","reasons":["too many"],"expiresAt":"2027-01-14T08:00:00Z"}}`
	if _, err := run(t, env(f), "", "vm", "add-device", "web", "key"); err == nil || !strings.Contains(err.Error(), "approval request a1") {
		t.Errorf("held: %v", err)
	}
}
