package cli

import (
	"errors"
	"strings"
	"testing"

	"github.com/yorel-tech/muxon-core/clients/muxon"
)

const groupUUID = "44444444-4444-4444-4444-444444444444"

func placementServer(t *testing.T) *fake {
	base := "/tenants/" + tenantID
	groups := base + "/datacenters/dc/placement-groups"
	db := `{"id":"` + groupUUID + `","name":"db","rule":"APART","strength":"REQUIRED","state":"NOT_MET","vms":[{"id":"a","name":"db1"},{"id":"b","name":"db2"}]}`
	vm := `{"id":"` + vmUUID + `","name":"web","status":"ACTIVE","tenant_datacenter_grant_id":"grant","placement_group":{"id":"` + groupUUID + `","name":"db"}}`
	return newFake(t, map[string]string{
		"GET /info":                                             `{"edition":"enterprise","capabilities":["compute.placement"]}`,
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

func TestPlacementGroupsInCore(t *testing.T) {
	f := placementServer(t)
	f.answers["GET /info"] = `{"edition":"core","capabilities":[]}`
	delete(f.answers, "GET /tenants/"+tenantID+"/datacenters/dc/placement-groups")
	if _, err := run(t, env(f), "", "placement-group", "--datacenter", "east", "list"); !errors.Is(err, muxon.ErrNoPlacement) {
		t.Errorf("unexpected error %v", err)
	}
}
