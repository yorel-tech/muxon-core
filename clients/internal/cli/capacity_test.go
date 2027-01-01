package cli

import (
	"errors"
	"strings"
	"testing"

	"github.com/yorel-tech/muxon-core/clients/muxon"
)

func capacityServer(t *testing.T) *fake {
	base := "/tenants/" + tenantID
	vm := `{"id":"` + vmUUID + `","name":"web","status":"ACTIVE","spec":{"compute":{"cpus":4,"memorySizeMb":8192,"guaranteedCpus":1.5}},` +
		`"guarantee":{"cpus":1.5,"memoryMb":4096,"ownCpus":true,"ownMemory":false}}`
	return newFake(t, map[string]string{
		"GET /info":                    `{"edition":"enterprise","capabilities":["compute.guarantees"]}`,
		"GET /datacenters":             `{"total":1,"items":[{"id":"dc","name":"east"}]}`,
		"GET /datacenters/dc/settings": `{"providerType":"PROXMOX","vmClasses":["small"],"memoryOvercommitAllowed":true,"hostMemoryMb":4096}`,
		"PUT /datacenters/dc/settings": `{}`,
		"GET /datacenters/dc/capacity-summary": `{"serverCount":3,"spareServers":1,` +
			`"memory":{"installed":393216,"usable":368640,"given":102400,"limits":204800,"tenantsWithoutLimit":1,"limitsExceedHardware":false,"ratio":1,"guaranteed":51200,"guaranteedToVms":1024,"guaranteeable":194560},` +
			`"cpu":{"installed":96,"usable":96,"given":40,"limits":0,"tenantsWithoutLimit":0,"limitsExceedHardware":false}}`,
		"GET " + base + "/datacenters":                  `{"total":1,"items":[{"id":"grant","datacenter":{"id":"dc","name":"east"}}]}`,
		"GET " + base + "/datacenters/dc":               `{"id":"grant","datacenter":{"id":"dc","name":"east"},"guarantee":{"cpuPercent":25,"memoryPercent":50}}`,
		"PUT " + base + "/datacenters/dc/guarantee":     `{"cpuPercent":25,"memoryPercent":60,"cpus":8,"memoryMb":61440,"usedCpus":1.5,"usedMemoryMb":4096}`,
		"GET " + base + "/vms":                          `{"total":1,"items":[` + vm + `]}`,
		"GET " + base + "/vms/" + vmUUID:                vm,
		"PUT " + base + "/vms/" + vmUUID + "/guarantee": `{"cpus":1.5,"memoryMb":2048,"ownCpus":true,"ownMemory":true}`,
		"POST " + base + "/vms":                         `{"id":"` + vmUUID + `","job":{"id":"j"}}`,
		"GET " + base + "/jobs/j":                       `{"id":"j","status":"COMPLETED"}`,
	})
}

func TestCapacityCommands(t *testing.T) {
	f := capacityServer(t)
	grant := "PUT /tenants/" + tenantID + "/datacenters/dc/guarantee"
	vm := "PUT /tenants/" + tenantID + "/vms/" + vmUUID + "/guarantee"
	for _, c := range []struct {
		args          []string
		request, body string
		want          []string
	}{
		{args: []string{"datacenter", "capacity", "east"},
			want: []string{"384", "360", "100", "200 (1 tenants without)", "50", "190", "CPUs", "96", "-"}},
		// The other settings stay as they are.
		{args: []string{"datacenter", "set-capacity", "east", "--memory-overcommit=false"}, request: "PUT /datacenters/dc/settings",
			body: `{"hostMemoryMb":4096,"memoryOvercommitAllowed":false,"providerType":"PROXMOX","vmClasses":["small"]}`},
		{args: []string{"datacenter", "set-capacity", "east", "--host-memory-mb", "0"}, request: "PUT /datacenters/dc/settings",
			body: `"hostMemoryMb":0,"memoryOvercommitAllowed":true`},
		{args: []string{"datacenter", "guarantee", "east", "--memory-percent", "60"}, request: grant,
			body: `{"cpuPercent":25,"memoryPercent":60}`, want: []string{"60", "4", "8", "1.5"}},
		{args: []string{"vm", "guarantee", "web", "--memory-mb", "2048"}, request: vm,
			body: `{"cpus":1.5,"memoryMb":2048}`, want: []string{"1.5", "2", "VM"}},
		{args: []string{"vm", "guarantee", "web", "--cpus", "share"}, request: vm, body: `{"cpus":null,"memoryMb":null}`},
		{args: []string{"vm", "guarantee", "web", "--cpus", "0"}, request: vm, body: `{"cpus":0,"memoryMb":null}`},
		{args: []string{"vm", "create", "db", "--datacenter", "east", "--compute-profile", vmUUID, "--guaranteed-memory-mb", "0", "--guaranteed-cpus", "2"},
			body: `"compute":{"guaranteedCpus":2,"guaranteedMemoryMb":0}`},
	} {
		f.requests, f.bodies = nil, nil
		out, err := run(t, env(f), "", c.args...)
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
}

func TestCapacityCommandsThatSayNothing(t *testing.T) {
	f := capacityServer(t)
	for _, args := range [][]string{
		{"datacenter", "set-capacity", "east"}, {"datacenter", "guarantee", "east"}, {"vm", "guarantee", "web"},
		{"vm", "guarantee", "web", "--cpus", "-1"}, {"vm", "guarantee", "web", "--cpus", "NaN"},
		{"vm", "guarantee", "web", "--memory-mb", "1.5"}, {"vm", "guarantee", "web", "--memory-mb", "much"},
		{"datacenter", "capacity", "west"},
	} {
		if _, err := run(t, env(f), "", args...); err == nil {
			t.Errorf("%v was accepted", args)
		}
	}
	for _, request := range f.requests {
		if strings.HasPrefix(request, "PUT") {
			t.Errorf("sent %s", request)
		}
	}
}

func TestGuaranteesInCore(t *testing.T) {
	f := capacityServer(t)
	f.answers["GET /info"] = `{"edition":"core","capabilities":[]}`
	delete(f.answers, "PUT /tenants/"+tenantID+"/vms/"+vmUUID+"/guarantee")
	delete(f.answers, "PUT /tenants/"+tenantID+"/datacenters/dc/guarantee")
	for _, args := range [][]string{
		{"vm", "guarantee", "web", "--cpus", "1"}, {"datacenter", "guarantee", "east", "--cpu-percent", "1"},
	} {
		if _, err := run(t, env(f), "", args...); !errors.Is(err, muxon.ErrNoGuarantees) {
			t.Errorf("%v: unexpected error %v", args, err)
		}
	}
}
