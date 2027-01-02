//go:build integration

// Package test runs the CLI and the Terraform provider against a running Muxon Core. See
// ../README.md for the settings. The tests fail, and are not skipped, when a setting is missing.
package test

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"os"
	"regexp"
	"strings"
	"testing"
	"time"

	"github.com/hashicorp/terraform-plugin-framework/providerserver"
	"github.com/hashicorp/terraform-plugin-go/tfprotov6"
	"github.com/hashicorp/terraform-plugin-testing/helper/resource"

	"github.com/yorel-tech/muxon-core/clients/internal/cli"
	"github.com/yorel-tech/muxon-core/clients/internal/provider"
	"github.com/yorel-tech/muxon-core/clients/muxon"
)

func setting(t *testing.T, name string) string {
	t.Helper()
	v := os.Getenv(name)
	if v == "" {
		t.Fatalf("set %s", name)
	}
	return v
}

func admin(t *testing.T) *muxon.Client {
	t.Helper()
	c, err := muxon.New(muxon.Config{Endpoint: setting(t, "MUXON_ITS_ENDPOINT"), Token: setting(t, "MUXON_ITS_TOKEN")})
	if err != nil {
		t.Fatal(err)
	}
	c.PollInterval = 500 * time.Millisecond
	return c
}

func unique(prefix string) string {
	return fmt.Sprintf("%s-%d", prefix, time.Now().UnixNano()%1_000_000_000)
}

// datacenter creates a datacenter with no hypervisor behind it.
func datacenter(t *testing.T, c *muxon.Client) (id, name string) {
	t.Helper()
	post := func(path string, body map[string]any) string {
		var out muxon.Ref
		if err := c.Do(context.Background(), "POST", path, nil, body, &out); err != nil {
			t.Fatal(err)
		}
		return out.ID
	}
	name = unique("clients-dc")
	providerID := post("/providers", map[string]any{"name": name, "type": "LIBVIRT", "endpoint": "libvirt://localhost",
		"credentials": map[string]any{"sshPrivateKey": "not-a-real-key"}})
	cluster := post("/providers/"+providerID+"/node-clusters", map[string]any{"name": name})
	return post("/datacenters", map[string]any{"name": name, "nodeClusterId": cluster,
		"capacity": map[string]any{"totalCpus": 100, "totalMemoryGb": 400, "totalStorageGb": 2000},
		"settings": map[string]any{"providerType": "LIBVIRT"}}), name
}

func factories() map[string]func() (tfprotov6.ProviderServer, error) {
	return map[string]func() (tfprotov6.ProviderServer, error){
		"muxon": providerserver.NewProtocol6WithError(provider.New("test")()),
	}
}

func needsTerraform(t *testing.T) {
	setting(t, "TF_ACC_TERRAFORM_PATH")
	t.Setenv("MUXON_ENDPOINT", setting(t, "MUXON_ITS_ENDPOINT"))
	t.Setenv("MUXON_TOKEN", setting(t, "MUXON_ITS_TOKEN"))
}

func network(tenantID, dc string, maxVMs int, description, stack string) string {
	return fmt.Sprintf(`
provider "muxon" {}

data "muxon_datacenter" "dc" {
  name = %[2]q
}

resource "muxon_datacenter_grant" "g" {
  tenant_id     = %[1]q
  datacenter_id = data.muxon_datacenter.dc.id
  max_vms       = %[3]d
}

data "muxon_compute_profile" "small" {
  tenant_id = %[1]q
  name      = "Small"
}

resource "muxon_vpc" "v" {
  tenant_id   = %[1]q
  name        = "net"
  cidr        = "10.50.0.0/16"
  description = %[4]q
}

resource "muxon_subnet" "s" {
  tenant_id     = %[1]q
  vpc_id        = muxon_vpc.v.id
  datacenter_id = muxon_datacenter_grant.g.datacenter_id
  name          = "front"
  cidr          = "10.50.1.0/24"
  dns_servers   = ["10.50.1.2"]
}

resource "muxon_security_group" "web" {
  tenant_id = %[1]q
  vpc_id    = muxon_vpc.v.id
  name      = "web"
}

resource "muxon_security_group_rule" "https" {
  tenant_id         = %[1]q
  vpc_id            = muxon_vpc.v.id
  security_group_id = muxon_security_group.web.id
  direction         = "ingress"
  protocol          = "tcp"
  port_range_min    = 443
  port_range_max    = 443
  cidr              = "0.0.0.0/0"
}

resource "muxon_stack" "app" {
  tenant_id     = %[1]q
  datacenter_id = muxon_datacenter_grant.g.datacenter_id
  name          = %[5]q
}
`, tenantID, dc, maxVMs, description, stack)
}

func TestTerraformNetworkAndStack(t *testing.T) {
	needsTerraform(t)
	c := admin(t)
	_, dc := datacenter(t, c)
	// A tenant that had a VPC cannot be deleted, so this one is made outside Terraform.
	tenant, err := c.CreateTenant(context.Background(), unique("tfnet"), "")
	if err != nil {
		t.Fatal(err)
	}

	importID := func(address string, keys ...string) resource.ImportStateIdFunc {
		return func(s *terraformState) (string, error) { return idFrom(s, address, keys...) }
	}
	imported := func(address string, keys ...string) resource.TestStep {
		return resource.TestStep{ResourceName: address, ImportState: true, ImportStateVerify: true,
			ImportStateIdFunc: importID(address, keys...)}
	}
	rule := imported("muxon_security_group_rule.https", "tenant_id", "vpc_id", "security_group_id", "id")
	// An import has no configuration to take the case of these from.
	rule.ImportStateVerifyIgnore = []string{"direction", "protocol"}

	resource.Test(t, resource.TestCase{
		ProtoV6ProviderFactories: factories(),
		Steps: []resource.TestStep{
			{Config: network(tenant.ID, dc, 5, "one", "app"), Check: resource.ComposeTestCheckFunc(
				resource.TestCheckResourceAttrSet("muxon_subnet.s", "id"),
				resource.TestCheckResourceAttr("muxon_datacenter_grant.g", "max_vms", "5"),
				resource.TestCheckResourceAttrSet("data.muxon_compute_profile.small", "id"),
			)},
			{Config: network(tenant.ID, dc, 7, "two", "app2"), Check: resource.ComposeTestCheckFunc(
				resource.TestCheckResourceAttr("muxon_datacenter_grant.g", "max_vms", "7"),
				resource.TestCheckResourceAttr("muxon_vpc.v", "description", "two"),
				resource.TestCheckResourceAttr("muxon_stack.app", "name", "app2"),
			)},
			imported("muxon_datacenter_grant.g", "tenant_id", "datacenter_id"),
			imported("muxon_vpc.v", "tenant_id", "id"),
			imported("muxon_subnet.s", "tenant_id", "vpc_id", "id"),
			imported("muxon_security_group.web", "tenant_id", "vpc_id", "id"),
			rule,
			imported("muxon_stack.app", "tenant_id", "datacenter_id", "id"),
		},
	})
}

func TestTerraformTenant(t *testing.T) {
	needsTerraform(t)
	name := unique("tf")
	config := func(displayName string) string {
		return fmt.Sprintf(`
provider "muxon" {}

resource "muxon_tenant" "t" {
  name         = %q
  display_name = %q
}

data "muxon_tenant" "found" {
  name = muxon_tenant.t.name
}
`, name, displayName)
	}
	same := resource.TestCheckResourceAttrPair("data.muxon_tenant.found", "id", "muxon_tenant.t", "id")
	resource.Test(t, resource.TestCase{
		ProtoV6ProviderFactories: factories(),
		Steps: []resource.TestStep{
			{Config: config("First"), Check: same},
			{Config: config("Second"), Check: resource.TestCheckResourceAttr("muxon_tenant.t", "display_name", "Second")},
			{ResourceName: "muxon_tenant.t", ImportState: true, ImportStateVerify: true},
		},
	})
}

// No hypervisor is behind the test server, so a VM is accepted and then fails to be built.
func TestTerraformReportsAVMThatCannotBeBuilt(t *testing.T) {
	needsTerraform(t)
	c := admin(t)
	dcID, _ := datacenter(t, c)
	tenant, err := c.CreateTenant(context.Background(), unique("tfvm"), "")
	if err != nil {
		t.Fatal(err)
	}
	grant, err := c.CreateGrant(context.Background(), tenant.ID, dcID, nil)
	if err != nil {
		t.Fatal(err)
	}
	resource.Test(t, resource.TestCase{
		ProtoV6ProviderFactories: factories(),
		Steps: []resource.TestStep{
			{
				Config: fmt.Sprintf(`
provider "muxon" {}

resource "muxon_vm" "web" {
  tenant_id           = %q
  datacenter_grant_id = %q
  name                = "web"
  cpus                = 1
  memory_mb           = 1024
  disk {
    size_gb = 10
  }
}
`, tenant.ID, grant.ID),
				ExpectError: regexp.MustCompile("The VM was not built"),
			},
			// The server cannot delete a VM it never built, so forget it instead of destroying it.
			{Config: `
provider "muxon" {}

removed {
  from = muxon_vm.web
  lifecycle {
    destroy = false
  }
}
`},
		},
	})
}

func TestCLI(t *testing.T) {
	c := admin(t)
	_, dc := datacenter(t, c)
	tenant := unique("cli")
	env := map[string]string{
		"MUXON_ENDPOINT": setting(t, "MUXON_ITS_ENDPOINT"), "MUXON_TOKEN": setting(t, "MUXON_ITS_TOKEN"),
		"MUXON_CONFIG": t.TempDir() + "/config.json",
	}
	run := func(args ...string) (string, error) {
		var out bytes.Buffer
		cmd := cli.New(func(k string) string { return env[k] }, strings.NewReader(""))
		cmd.SetOut(&out)
		cmd.SetErr(&out)
		cmd.SetArgs(args)
		ctx, cancel := context.WithTimeout(context.Background(), 2*time.Minute)
		defer cancel()
		err := cmd.ExecuteContext(ctx)
		return out.String(), err
	}
	ok := func(args ...string) string {
		t.Helper()
		out, err := run(args...)
		if err != nil {
			t.Fatalf("muxon %v: %v\n%s", args, err, out)
		}
		return out
	}
	ok("tenant", "create", tenant)
	env["MUXON_TENANT"] = tenant
	grantDatacenter(t, c, tenant, dc)

	ok("vpc", "create", "net", "--cidr", "10.60.0.0/16")
	ok("subnet", "create", "front", "--vpc", "net", "--cidr", "10.60.1.0/24", "--datacenter", dc)
	ok("security-group", "create", "web", "--vpc", "net")
	ok("security-group", "rule", "add", "web", "--vpc", "net", "--protocol", "tcp", "--ports", "8000-8100", "--cidr", "10.0.0.0/8")
	if out := ok("security-group", "rule", "list", "web", "--vpc", "net"); !strings.Contains(out, "8000-8100") {
		t.Error(out)
	}
	ok("stack", "create", "app", "--datacenter", dc)
	var stacks []muxon.Stack
	if err := json.Unmarshal([]byte(ok("stack", "list", "--datacenter", dc, "-o", "json")), &stacks); err != nil || len(stacks) != 1 {
		t.Fatal(stacks, err)
	}
	if out := ok("compute-profile", "list"); !strings.Contains(out, "Small") {
		t.Error(out)
	}

	out, err := run("vm", "create", "web", "--datacenter", dc, "--compute-profile", "Small", "--disk", "10")
	if err == nil || !strings.Contains(err.Error(), "was created but is not ready") {
		t.Errorf("expected the build to fail without a hypervisor: %v\n%s", err, out)
	}
	if out := ok("vm", "list"); !strings.Contains(out, "web") {
		t.Error(out)
	}
	ok("vm", "update", "web", "--move-while-running=false")
	if out := ok("vm", "get", "web", "-o", "json"); !strings.Contains(out, `"moveWhileRunning": false`) {
		t.Error(out)
	}
	ok("vm", "moves", "--datacenter", dc)
	if out, err := run("vm", "move", "web"); err == nil || !strings.Contains(err.Error(), "409") {
		t.Errorf("a VM that was never built: %v\n%s", err, out)
	}
	if out := ok("job", "list"); !strings.Contains(out, "VM_CREATE") {
		t.Error(out)
	}
	for _, args := range [][]string{
		{"backup", "policies"}, {"backup", "deleted-vms"}, {"backup", "list", "web"}, {"backup", "create", "web"},
	} {
		if out, err := run(args...); err == nil || !strings.Contains(err.Error(), "need Muxon Enterprise") {
			t.Errorf("%v in Core: %v\n%s", args, err, out)
		}
	}

	ok("placement-group", "list", "--datacenter", dc)
	if out, err := run("placement-group", "create", "db", "--datacenter", dc, "--apart"); err == nil ||
		!strings.Contains(err.Error(), "at least three servers") {
		t.Errorf("a placement group without servers: %v\n%s", err, out)
	}
	if out, err := run("vm", "create", "gpu", "--datacenter", dc, "--compute-profile", "Small", "--disk", "10", "--device", "gpu"); err == nil ||
		!strings.Contains(err.Error(), "422") {
		t.Errorf("a device that the datacenter does not offer: %v\n%s", err, out)
	}
	if out := ok("vm", "devices", "web", "-o", "json"); strings.Contains(out, "slot") {
		t.Errorf("devices of a VM without any: %s", out)
	}
	for _, args := range [][]string{{"add-device", "web", "gpu"}, {"remove-device", "web", "gpu"}} {
		if out, err := run(append([]string{"vm"}, args...)...); err == nil {
			t.Errorf("%v was accepted:\n%s", args, out)
		}
	}

	ok("datacenter", "set-capacity", dc, "--memory-overcommit=false", "--host-memory-mb", "4096")
	var capacity muxon.CapacitySummary
	if err := json.Unmarshal([]byte(ok("datacenter", "capacity", dc, "-o", "json")), &capacity); err != nil ||
		capacity.Memory.Ratio == nil || *capacity.Memory.Ratio != 1 || capacity.Memory.Given == 0 || capacity.Memory.Guaranteed != nil {
		t.Errorf("capacity %+v %v", capacity, err)
	}
	for _, args := range [][]string{{"datacenter", "guarantee", dc, "--cpu-percent", "10"}, {"vm", "guarantee", "web", "--cpus", "1"}} {
		if out, err := run(args...); err == nil || !strings.Contains(err.Error(), "need Muxon Enterprise") {
			t.Errorf("%v in Core: %v\n%s", args, err, out)
		}
	}
	if out, err := run("vm", "create", "sure", "--datacenter", dc, "--compute-profile", "Small", "--disk", "10", "--guaranteed-cpus", "1"); err == nil ||
		!strings.Contains(err.Error(), "422") {
		t.Errorf("a guarantee in Core: %v\n%s", err, out)
	}

	ok("stack", "delete", "app", "--datacenter", dc)
	ok("security-group", "delete", "web", "--vpc", "net")
	ok("subnet", "delete", "front", "--vpc", "net")
	ok("vpc", "delete", "net")
}

func grantDatacenter(t *testing.T, c *muxon.Client, tenantName, dcName string) {
	t.Helper()
	ctx := context.Background()
	tenants, err := c.ListTenants(ctx)
	if err != nil {
		t.Fatal(err)
	}
	dcs, err := c.ListDatacenters(ctx)
	if err != nil {
		t.Fatal(err)
	}
	var tenantID, dcID string
	for _, x := range tenants {
		if x.Name == tenantName {
			tenantID = x.ID
		}
	}
	for _, x := range dcs {
		if x.Name == dcName {
			dcID = x.ID
		}
	}
	if _, err := c.CreateGrant(ctx, tenantID, dcID, nil); err != nil {
		t.Fatal(err)
	}
}

func TestServiceAccountSignIn(t *testing.T) {
	c, err := muxon.New(muxon.Config{
		Endpoint: setting(t, "MUXON_ITS_ENDPOINT"), ClientID: setting(t, "MUXON_ITS_CLIENT_ID"),
		ClientSecret: setting(t, "MUXON_ITS_CLIENT_SECRET"), TokenURL: setting(t, "MUXON_ITS_TOKEN_URL"),
	})
	if err != nil {
		t.Fatal(err)
	}
	if _, err := c.MyTenants(context.Background()); err != nil {
		t.Fatal(err)
	}
}
