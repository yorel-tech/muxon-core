package provider

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"regexp"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/hashicorp/terraform-plugin-framework/providerserver"
	"github.com/hashicorp/terraform-plugin-go/tfprotov6"
	"github.com/hashicorp/terraform-plugin-testing/helper/resource"
	"github.com/hashicorp/terraform-plugin-testing/terraform"

	"github.com/yorel-tech/muxon-core/clients/muxon"
)

// vmServer is a Muxon that can build VMs.
type vmServer struct {
	mu        sync.Mutex
	vm        map[string]any
	jobStatus string
	creates   []string
	// held makes new VMs wait for approval.
	held bool
	// policies turns it into Enterprise, where new VMs get the first one.
	policies []string
	// groups adds placement groups. The one of the test gets the ID "g1".
	groups map[string]map[string]any
	// refusal is the answer to every new VM.
	refusal string
	// guarantees turns it into Enterprise with guarantees.
	guarantees bool
	// stopped lets PCI devices change.
	stopped bool
	// deviceCalls are the devices that were added and removed.
	deviceCalls []string
}

// setDevices gives the VM its devices, and keeps the counts in its spec. What is called "gpu" is a PCI device.
func (s *vmServer) setDevices(devices []muxon.VMDevice) {
	counts := []muxon.Device{}
	for _, d := range devices {
		i := slices.IndexFunc(counts, func(c muxon.Device) bool { return c.Type == d.Type })
		if i < 0 {
			counts = append(counts, muxon.Device{Type: d.Type, Count: 1})
		} else {
			counts[i].Count++
		}
	}
	s.vm["devices"], s.vm["spec"].(map[string]any)["devices"] = devices, counts
}

// devices adds or removes one.
func (s *vmServer) devices(w http.ResponseWriter, r *http.Request, slot string) {
	all, _ := s.vm["devices"].([]muxon.VMDevice)
	d := muxon.VMDevice{Kind: "USB"}
	if slot != "" {
		d = all[slices.IndexFunc(all, func(d muxon.VMDevice) bool { return fmt.Sprint(d.Slot) == slot })]
	} else {
		_ = json.NewDecoder(r.Body).Decode(&d)
		if d.Type == "gpu" {
			d.Kind = "PCI"
		}
	}
	if d.Kind == "PCI" && !s.stopped {
		w.WriteHeader(http.StatusConflict)
		_, _ = io.WriteString(w, `{"code":"CONFLICT","message":"Stop the VM before you change a device of the type \"gpu\""}`)
		return
	}
	if slot != "" {
		all = slices.DeleteFunc(slices.Clone(all), func(o muxon.VMDevice) bool { return o.Slot == d.Slot })
	} else {
		for _, o := range all {
			d.Slot = max(d.Slot, o.Slot+1)
		}
		all = append(slices.Clone(all), d)
	}
	s.deviceCalls = append(s.deviceCalls, r.Method+" "+d.Type)
	s.setDevices(all)
	_, _ = io.WriteString(w, `{"operation_id":"removal"}`)
}

// placement answers for groups, and says whether the path was one of theirs.
func (s *vmServer) placement(w http.ResponseWriter, r *http.Request, path string) bool {
	if path == "/datacenters" {
		_, _ = io.WriteString(w, `{"total":1,"items":[{"id":"g","datacenter":{"id":"dc","name":"east"}}]}`)
		return true
	}
	rest, ok := strings.CutPrefix(path, "/datacenters/dc/placement-groups")
	if !ok {
		return false
	}
	parts := strings.Split(strings.Trim(rest, "/"), "/")
	id := parts[0]
	if len(parts) == 3 {
		if r.Method == http.MethodPut {
			s.vm["placement_group"] = map[string]any{"id": id, "name": id, "state": "MET"}
		} else {
			delete(s.vm, "placement_group")
		}
		_ = json.NewEncoder(w).Encode(s.groups[id])
		return true
	}
	switch r.Method {
	case http.MethodPost, http.MethodPut:
		var req map[string]any
		_ = json.NewDecoder(r.Body).Decode(&req)
		if id == "" {
			id = "id-" + req["name"].(string)
		}
		req["id"] = id
		s.groups[id] = req
	case http.MethodDelete:
		delete(s.groups, id)
		w.WriteHeader(http.StatusNoContent)
		return true
	}
	if s.groups[id] == nil {
		w.WriteHeader(http.StatusNotFound)
		return true
	}
	_ = json.NewEncoder(w).Encode(s.groups[id])
	return true
}

func (s *vmServer) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	s.mu.Lock()
	defer s.mu.Unlock()
	path := strings.TrimPrefix(r.URL.Path, "/api/v1/tenants/t")
	backup := func(policy any) map[string]any {
		if policy == nil {
			return map[string]any{"status": "NONE"}
		}
		return map[string]any{"status": "WAITING", "policy_id": policy}
	}
	switch {
	case s.groups != nil && s.placement(w, r, path):
	case r.Method == http.MethodPost && path == "/vms" && s.refusal != "":
		w.WriteHeader(http.StatusUnprocessableEntity)
		_, _ = io.WriteString(w, s.refusal)
	case path == "/api/v1/info" && s.policies != nil:
		_, _ = io.WriteString(w, `{"edition":"enterprise","capabilities":["data.backup"]}`)
	case path == "/api/v1/info" && s.guarantees:
		_, _ = io.WriteString(w, `{"edition":"enterprise","capabilities":["compute.guarantees"]}`)
	case path == "/vms/vm1/guarantee" && s.guarantees:
		var req map[string]any
		_ = json.NewDecoder(r.Body).Decode(&req)
		compute := s.vm["spec"].(map[string]any)["compute"].(map[string]any)
		compute["guaranteedCpus"], compute["guaranteedMemoryMb"] = req["cpus"], req["memoryMb"]
		_, _ = io.WriteString(w, `{}`)
	case path == "/vms/vm1/guarantee":
		w.WriteHeader(http.StatusNotFound)
	case path == "/api/v1/info":
		_, _ = io.WriteString(w, `{"edition":"core","capabilities":[]}`)
	case path == "/backup-policies" && s.policies != nil:
		list := []map[string]string{}
		for _, id := range s.policies {
			list = append(list, map[string]string{"id": id, "name": "name of " + id})
		}
		_ = json.NewEncoder(w).Encode(map[string]any{"policies": list})
	case path == "/vms/vm1/backup-policy" && s.policies != nil:
		var req map[string]any
		_ = json.NewDecoder(r.Body).Decode(&req)
		s.vm["backup"] = backup(req["policyId"])
		_, _ = io.WriteString(w, `{}`)
	case path == "/backup-policies" || path == "/vms/vm1/backup-policy":
		w.WriteHeader(http.StatusNotFound)
	case r.Method == http.MethodPost && path == "/vms":
		body, _ := io.ReadAll(r.Body)
		s.creates = append(s.creates, string(body))
		var req map[string]any
		_ = json.Unmarshal(body, &req)
		req["id"], req["status"], req["ip_addresses"] = "vm1", "ACTIVE", []string{"10.0.0.9"}
		compute := map[string]any{"cpus": 2, "memorySizeMb": 4096}
		if asked, ok := req["spec"].(map[string]any)["compute"].(map[string]any); ok && asked["cpuType"] != nil {
			compute["cpuType"] = asked["cpuType"]
		} else if ok {
			compute["guaranteedCpus"], compute["guaranteedMemoryMb"] = asked["guaranteedCpus"], asked["guaranteedMemoryMb"]
		}
		req["spec"].(map[string]any)["compute"] = compute
		if req["moveWhileRunning"] == nil {
			req["moveWhileRunning"] = true
		}
		if group := req["placement_group_id"]; group != nil {
			req["placement_group"] = map[string]any{"id": group, "name": group, "state": "UNKNOWN"}
		}
		if s.policies != nil {
			policy := req["backup_policy_id"]
			if policy == nil {
				policy = s.policies[0]
			}
			req["backup"] = backup(policy)
		}
		s.vm = req
		if asked, ok := req["spec"].(map[string]any)["devices"].([]any); ok {
			var devices []muxon.VMDevice
			for _, a := range asked {
				d := a.(map[string]any)
				for range int(d["count"].(float64)) {
					devices = append(devices, muxon.VMDevice{Slot: int64(len(devices)), Type: d["type"].(string), Kind: "USB"})
				}
			}
			s.setDevices(devices)
		}
		if s.held {
			// Approved while Terraform is not looking.
			w.WriteHeader(http.StatusAccepted)
			_, _ = io.WriteString(w, `{"approval":{"id":"a1","approver":"TENANT","reasons":["too large"],"expiresAt":"2027-01-14T08:00:00Z"}}`)
			return
		}
		_, _ = io.WriteString(w, `{"id":"vm1","job":{"id":"j"}}`)
	case path == "/jobs/removal":
		_, _ = io.WriteString(w, `{"id":"removal","status":"COMPLETED"}`)
	case path == "/jobs/j":
		_ = json.NewEncoder(w).Encode(map[string]string{"id": "j", "status": s.jobStatus, "errorMessage": "no room"})
	case s.vm == nil:
		w.WriteHeader(http.StatusNotFound)
	case strings.HasPrefix(path, "/vms/vm1/devices"):
		s.devices(w, r, strings.TrimPrefix(strings.TrimPrefix(path, "/vms/vm1/devices"), "/"))
	case r.Method == http.MethodGet:
		_ = json.NewEncoder(w).Encode(s.vm)
	case r.Method == http.MethodPatch:
		var req map[string]any
		_ = json.NewDecoder(r.Body).Decode(&req)
		for name, value := range req {
			s.vm[name] = value
		}
		_ = json.NewEncoder(w).Encode(s.vm)
	case r.Method == http.MethodDelete:
		s.vm = nil
		_, _ = io.WriteString(w, `{"operation_id":"removal"}`)
	}
}

func factories() map[string]func() (tfprotov6.ProviderServer, error) {
	p := &muxonProvider{version: "test", pollInterval: time.Millisecond}
	return map[string]func() (tfprotov6.ProviderServer, error){
		"muxon": providerserver.NewProtocol6WithError(p),
	}
}

func needsTerraform(t *testing.T) {
	if os.Getenv("TF_ACC_TERRAFORM_PATH") == "" {
		t.Skip("set TF_ACC_TERRAFORM_PATH to a terraform or tofu binary to run the provider tests")
	}
}

func config(url, description string) string {
	return `
provider "muxon" {
  endpoint = "` + url + `"
  token    = "t"
}

resource "muxon_vm" "web" {
  tenant_id           = "t"
  datacenter_grant_id = "g"
  name                = "web"
  description         = "` + description + `"
  disk {
    size_gb = 10
  }
  network_interface {
    subnet_id          = "sn"
    security_group_ids = ["sg"]
  }
}
`
}

func TestVMLifecycle(t *testing.T) {
	needsTerraform(t)
	s := &vmServer{jobStatus: "COMPLETED"}
	srv := httptest.NewServer(s)
	defer srv.Close()
	resource.UnitTest(t, resource.TestCase{
		ProtoV6ProviderFactories: factories(),
		Steps: []resource.TestStep{
			{Config: config(srv.URL, "one"), Check: resource.ComposeTestCheckFunc(
				resource.TestCheckResourceAttr("muxon_vm.web", "id", "vm1"),
				resource.TestCheckResourceAttr("muxon_vm.web", "cpus", "2"),
				resource.TestCheckResourceAttr("muxon_vm.web", "memory_mb", "4096"),
				resource.TestCheckResourceAttr("muxon_vm.web", "ip_addresses.0", "10.0.0.9"),
			)},
			{Config: config(srv.URL, "two"), Check: resource.TestCheckResourceAttr("muxon_vm.web", "description", "two")},
			{ResourceName: "muxon_vm.web", ImportState: true, ImportStateId: "t/vm1", ImportStateVerify: true},
		},
	})
	if len(s.creates) != 1 || !strings.Contains(s.creates[0], `"sizeMb":10240`) {
		t.Errorf("creates %v", s.creates)
	}
	if s.vm != nil {
		t.Error("the VM was not destroyed")
	}
}

func TestBackupPolicyChangesInPlace(t *testing.T) {
	needsTerraform(t)
	s := &vmServer{jobStatus: "COMPLETED", policies: []string{"nightly", "hourly"}}
	srv := httptest.NewServer(s)
	defer srv.Close()
	with := func(line string) string {
		return strings.Replace(config(srv.URL, "one"), "  disk {", line+"\n  disk {", 1) + `
data "muxon_backup_policy" "hourly" {
  tenant_id = "t"
  name      = "name of hourly"
}
`
	}
	is := func(policy string) resource.TestCheckFunc {
		return resource.TestCheckResourceAttr("muxon_vm.web", "backup_policy_id", policy)
	}
	resource.UnitTest(t, resource.TestCase{
		ProtoV6ProviderFactories: factories(),
		Steps: []resource.TestStep{
			// The default of the tenant shows, and causes no change.
			{Config: with(""), Check: is("nightly")},
			{Config: with(`  backup_policy_id = data.muxon_backup_policy.hourly.id`), Check: is("hourly")},
			{ResourceName: "muxon_vm.web", ImportState: true, ImportStateId: "t/vm1", ImportStateVerify: true},
			{Config: with(`  backup_policy_id = ""`), Check: is("")},
			// Leaving it out again keeps what the VM has.
			{Config: with(""), PlanOnly: true},
		},
	})
	if len(s.creates) != 1 {
		t.Errorf("the VM was replaced: %v", s.creates)
	}
}

func TestPlacementOfVM(t *testing.T) {
	needsTerraform(t)
	s := &vmServer{jobStatus: "COMPLETED", groups: map[string]map[string]any{}}
	srv := httptest.NewServer(s)
	defer srv.Close()
	with := func(lines, strength string) string {
		return strings.Replace(config(srv.URL, "one"), "  disk {", lines+"\n  disk {", 1) + `
resource "muxon_placement_group" "db" {
  tenant_id     = "t"
  datacenter_id = "dc"
  name          = "db"
  rule          = "APART"
` + strength + `
}

resource "muxon_placement_group" "other" {
  tenant_id     = "t"
  datacenter_id = "dc"
  name          = "other"
  rule          = "TOGETHER"
}
`
	}
	hardware := `
  cpu_type = "v3"
  device {
    type = "gpu"
  }
`
	is := func(name, value string) resource.TestCheckFunc {
		return resource.TestCheckResourceAttr("muxon_vm.web", name, value)
	}
	creates := func(want int) resource.TestCheckFunc {
		return func(*terraform.State) error {
			if len(s.creates) != want {
				return fmt.Errorf("%d VMs were created, want %d: %v", len(s.creates), want, s.creates)
			}
			return nil
		}
	}
	resource.UnitTest(t, resource.TestCase{
		ProtoV6ProviderFactories: factories(),
		Steps: []resource.TestStep{
			{Config: with("  placement_group_id = muxon_placement_group.db.id"+hardware, ""), Check: resource.ComposeTestCheckFunc(
				is("placement_group_id", "id-db"), is("cpu_type", "v3"), is("device.0.count", "1"),
				resource.TestCheckResourceAttr("muxon_placement_group.db", "strength", "PREFERRED"), creates(1))},
			{ResourceName: "muxon_vm.web", ImportState: true, ImportStateId: "t/vm1", ImportStateVerify: true},
			{ResourceName: "muxon_placement_group.db", ImportState: true, ImportStateId: "t/dc/id-db", ImportStateVerify: true},
			// The group of a VM and its strength change in place.
			{Config: with("  placement_group_id = muxon_placement_group.other.id"+hardware, `  strength = "REQUIRED"`),
				Check: resource.ComposeTestCheckFunc(is("placement_group_id", "id-other"),
					resource.TestCheckResourceAttr("muxon_placement_group.db", "id", "id-db"), creates(1))},
			{Config: with(hardware, ""), Check: resource.ComposeTestCheckFunc(
				resource.TestCheckNoResourceAttr("muxon_vm.web", "placement_group_id"), creates(1))},
			// Another CPU type needs another VM.
			{Config: with(strings.Replace(hardware, "v3", "v4", 1), ""), Check: resource.ComposeTestCheckFunc(is("cpu_type", "v4"), creates(2))},
		},
	})
	if !strings.Contains(s.creates[0], `"devices":[{"type":"gpu","count":1}]`) {
		t.Errorf("creates %v", s.creates)
	}
	if len(s.groups) != 0 {
		t.Errorf("groups were left: %v", s.groups)
	}
}

func TestDevicesChangeInPlace(t *testing.T) {
	needsTerraform(t)
	s := &vmServer{jobStatus: "COMPLETED"}
	srv := httptest.NewServer(s)
	defer srv.Close()
	with := func(blocks ...string) string {
		lines := ""
		for _, b := range blocks {
			lines += "  device {\n" + b + "\n  }\n"
		}
		return strings.Replace(config(srv.URL, "one"), "  disk {", lines+"  disk {", 1)
	}
	dongle, two, gpu := `    type = "dongle"`, "    type = \"dongle\"\n    count = 2", `    type = "gpu"`
	calls := func(want ...string) resource.TestCheckFunc {
		return func(*terraform.State) error {
			got := s.deviceCalls
			s.deviceCalls = nil
			if !slices.Equal(got, want) || len(s.creates) != 1 {
				return fmt.Errorf("devices changed with %v, want %v; %d VMs were created", got, want, len(s.creates))
			}
			return nil
		}
	}
	resource.UnitTest(t, resource.TestCase{
		ProtoV6ProviderFactories: factories(),
		Steps: []resource.TestStep{
			{Config: with(), Check: calls()},
			// Everything is added to the running VM, which keeps its ID.
			{Config: with(dongle), Check: calls("POST dongle")},
			{Config: with(two), Check: calls("POST dongle")},
			// The order of the blocks, and how they are split, says nothing.
			{Config: with(dongle, dongle), Check: calls()},
			{ResourceName: "muxon_vm.web", ImportState: true, ImportStateId: "t/vm1",
				ImportStateVerify: true, ImportStateVerifyIgnore: []string{"device"}},
			{Config: with(two, gpu), ExpectError: regexp.MustCompile(`Stop the VM`)},
			{PreConfig: func() { s.stopped = true }, Config: with(dongle, gpu), Check: calls("DELETE dongle", "POST gpu")},
			// Someone took the devices away without Terraform.
			{PreConfig: func() { s.setDevices(nil) }, Config: with(gpu), Check: calls("POST gpu")},
			{Config: with(), Check: resource.ComposeTestCheckFunc(calls("DELETE gpu"),
				resource.TestCheckResourceAttr("muxon_vm.web", "device.#", "0"))},
		},
	})
}

func TestMoveWhileRunningChangesInPlace(t *testing.T) {
	needsTerraform(t)
	s := &vmServer{jobStatus: "COMPLETED"}
	srv := httptest.NewServer(s)
	defer srv.Close()
	with := func(line string) string {
		return strings.Replace(config(srv.URL, "one"), "  disk {", line+"\n  disk {", 1)
	}
	is := func(value string) resource.TestCheckFunc {
		return resource.TestCheckResourceAttr("muxon_vm.web", "move_while_running", value)
	}
	resource.UnitTest(t, resource.TestCase{
		ProtoV6ProviderFactories: factories(),
		Steps: []resource.TestStep{
			{Config: with("  move_while_running = false"), Check: is("false")},
			{ResourceName: "muxon_vm.web", ImportState: true, ImportStateId: "t/vm1", ImportStateVerify: true},
			{Config: with("  move_while_running = true"), Check: is("true")},
			// Leaving it out keeps what the VM has.
			{Config: with(""), PlanOnly: true},
		},
	})
	if len(s.creates) != 1 || !strings.Contains(s.creates[0], `"moveWhileRunning":false`) {
		t.Errorf("creates %v", s.creates)
	}
}

func TestRefusedPlacementNamesTheRule(t *testing.T) {
	needsTerraform(t)
	s := &vmServer{refusal: `{"code":"PLACEMENT_IMPOSSIBLE","message":"No server is left for the placement group \"db\"."}`}
	srv := httptest.NewServer(s)
	defer srv.Close()
	resource.UnitTest(t, resource.TestCase{
		ProtoV6ProviderFactories: factories(),
		Steps: []resource.TestStep{{Config: config(srv.URL, "one"),
			ExpectError: regexp.MustCompile(`placement\s+group\s+"db"`)}},
	})
}

func TestNewVMWithoutBackups(t *testing.T) {
	needsTerraform(t)
	s := &vmServer{jobStatus: "COMPLETED", policies: []string{"nightly"}}
	srv := httptest.NewServer(s)
	defer srv.Close()
	resource.UnitTest(t, resource.TestCase{
		ProtoV6ProviderFactories: factories(),
		Steps: []resource.TestStep{{
			Config: strings.Replace(config(srv.URL, "one"), "  disk {", "  backup_policy_id = \"\"\n  disk {", 1),
			Check:  resource.TestCheckResourceAttr("muxon_vm.web", "backup_policy_id", ""),
		}},
	})
}

func TestBackupPoliciesNeedEnterprise(t *testing.T) {
	needsTerraform(t)
	s := &vmServer{jobStatus: "COMPLETED"}
	srv := httptest.NewServer(s)
	defer srv.Close()
	resource.UnitTest(t, resource.TestCase{
		ProtoV6ProviderFactories: factories(),
		Steps: []resource.TestStep{
			{Config: config(srv.URL, "one"), Check: resource.TestCheckNoResourceAttr("muxon_vm.web", "backup_policy_id")},
			{Config: strings.Replace(config(srv.URL, "one"), "  disk {", "  backup_policy_id = \"p\"\n  disk {", 1),
				ExpectError: regexp.MustCompile(`need\s+Muxon\s+Enterprise`)},
		},
	})
}

func TestVMThatIsNotBuiltIsAnError(t *testing.T) {
	needsTerraform(t)
	s := &vmServer{jobStatus: "FAILED"}
	srv := httptest.NewServer(s)
	defer srv.Close()
	resource.UnitTest(t, resource.TestCase{
		ProtoV6ProviderFactories: factories(),
		Steps:                    []resource.TestStep{{Config: config(srv.URL, "one"), ExpectError: regexp.MustCompile("no room")}},
	})
}

func TestHeldVMFailsAndCanBeImportedAfterApproval(t *testing.T) {
	needsTerraform(t)
	s := &vmServer{jobStatus: "COMPLETED", held: true}
	srv := httptest.NewServer(s)
	defer srv.Close()
	resource.UnitTest(t, resource.TestCase{
		ProtoV6ProviderFactories: factories(),
		Steps: []resource.TestStep{
			{Config: config(srv.URL, "one"), ExpectError: regexp.MustCompile(`(?s)needs approval.*a1.*too\s+large`)},
			// Importing works only for a VM that is not in the state yet.
			{Config: config(srv.URL, "one"), ResourceName: "muxon_vm.web", ImportState: true, ImportStateId: "t/vm1", ImportStatePersist: true},
			{Config: config(srv.URL, "one"), PlanOnly: true},
		},
	})
	if len(s.creates) != 1 {
		t.Errorf("creates %v", s.creates)
	}
}

func TestImportIDs(t *testing.T) {
	if parts, err := importID("a/b", "tenant_id", "id"); err != nil || parts[1] != "b" {
		t.Error(parts, err)
	}
	for _, bad := range []string{"a", "a/", "a/b/c"} {
		if _, err := importID(bad, "tenant_id", "id"); err == nil {
			t.Errorf("%q accepted", bad)
		}
	}
}

func TestSchemasAreValid(t *testing.T) {
	server, err := providerserver.NewProtocol6WithError(New("test")())()
	if err != nil {
		t.Fatal(err)
	}
	resp, err := server.GetProviderSchema(context.Background(), &tfprotov6.GetProviderSchemaRequest{})
	if err != nil {
		t.Fatal(err)
	}
	for _, d := range resp.Diagnostics {
		t.Error(d.Summary, d.Detail)
	}
	if len(resp.ResourceSchemas) != 9 || len(resp.DataSourceSchemas) != 4 {
		t.Errorf("%d resources, %d data sources", len(resp.ResourceSchemas), len(resp.DataSourceSchemas))
	}
}
