package provider

import (
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"regexp"
	"slices"
	"strings"
	"sync"
	"testing"

	"github.com/hashicorp/terraform-plugin-testing/helper/resource"
	"github.com/hashicorp/terraform-plugin-testing/terraform"
)

func TestGuaranteeOfVMChangesInPlace(t *testing.T) {
	needsTerraform(t)
	s := &vmServer{jobStatus: "COMPLETED", guarantees: true}
	srv := httptest.NewServer(s)
	defer srv.Close()
	with := func(lines string) string {
		return strings.Replace(config(srv.URL, "one"), "  disk {", lines+"\n  disk {", 1)
	}
	is := func(name, value string) resource.TestCheckFunc {
		return resource.TestCheckResourceAttr("muxon_vm.web", name, value)
	}
	once := func(*terraform.State) error {
		if len(s.creates) != 1 {
			return fmt.Errorf("the VM was replaced: %v", s.creates)
		}
		return nil
	}
	resource.UnitTest(t, resource.TestCase{
		ProtoV6ProviderFactories: factories(),
		Steps: []resource.TestStep{
			{Config: with("  guaranteed_memory_mb = 2048"), Check: resource.ComposeTestCheckFunc(
				is("guaranteed_memory_mb", "2048"), resource.TestCheckNoResourceAttr("muxon_vm.web", "guaranteed_cpus"))},
			{ResourceName: "muxon_vm.web", ImportState: true, ImportStateId: "t/vm1", ImportStateVerify: true},
			{Config: with("  guaranteed_memory_mb = 0\n  guaranteed_cpus = 1.5"), Check: resource.ComposeTestCheckFunc(
				is("guaranteed_memory_mb", "0"), is("guaranteed_cpus", "1.5"), once)},
			{Config: with(""), Check: resource.ComposeTestCheckFunc(
				resource.TestCheckNoResourceAttr("muxon_vm.web", "guaranteed_cpus"),
				resource.TestCheckNoResourceAttr("muxon_vm.web", "guaranteed_memory_mb"), once)},
			{Config: with(""), PlanOnly: true},
		},
	})
	if !strings.Contains(s.creates[0], `"guaranteedMemoryMb":2048`) {
		t.Errorf("creates %v", s.creates)
	}
}

func TestGuaranteeOfVMNeedsEnterprise(t *testing.T) {
	needsTerraform(t)
	s := &vmServer{jobStatus: "COMPLETED"}
	srv := httptest.NewServer(s)
	defer srv.Close()
	resource.UnitTest(t, resource.TestCase{
		ProtoV6ProviderFactories: factories(),
		Steps: []resource.TestStep{
			{Config: config(srv.URL, "one")},
			{Config: strings.Replace(config(srv.URL, "one"), "  disk {", "  guaranteed_cpus = 1\n  disk {", 1),
				ExpectError: regexp.MustCompile(`need\s+Muxon\s+Enterprise`)},
		},
	})
}

// grantServer is a Muxon with one grant, which can guarantee at most 80%.
type grantServer struct {
	mu        sync.Mutex
	limits    map[string]any
	guarantee map[string]float64
	exists    bool
	// writes are the changes in their order.
	writes []string
}

func (s *grantServer) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	s.mu.Lock()
	defer s.mu.Unlock()
	refuse := func(message string) {
		w.WriteHeader(http.StatusUnprocessableEntity)
		_, _ = io.WriteString(w, `{"code":"CAPACITY_EXCEEDED","message":"`+message+`"}`)
	}
	path := strings.TrimPrefix(r.URL.Path, "/api/v1")
	if path == "/info" {
		_, _ = io.WriteString(w, `{"edition":"enterprise","capabilities":["compute.guarantees"]}`)
		return
	}
	if path == "/tenants/t/datacenters/dc/guarantee" {
		var share map[string]float64
		_ = json.NewDecoder(r.Body).Decode(&share)
		if share["memoryPercent"] > 0 && s.limits["maxMemoryGb"] == nil {
			refuse("A guarantee needs a limit.")
			return
		}
		if share["memoryPercent"] > 80 {
			refuse("The servers cannot guarantee this much.")
			return
		}
		s.guarantee = share
		s.writes = append(s.writes, "guarantee")
		_ = json.NewEncoder(w).Encode(share)
		return
	}
	switch r.Method {
	case http.MethodPost, http.MethodPut:
		var req struct {
			Limits map[string]any `json:"limits"`
		}
		_ = json.NewDecoder(r.Body).Decode(&req)
		if s.guarantee["memoryPercent"] > 0 && req.Limits["maxMemoryGb"] == nil {
			refuse("The limit is guaranteed.")
			return
		}
		s.limits, s.exists = req.Limits, true
		s.writes = append(s.writes, "limits")
	case http.MethodDelete:
		s.exists, s.guarantee = false, nil
		w.WriteHeader(http.StatusNoContent)
		return
	}
	if !s.exists {
		w.WriteHeader(http.StatusNotFound)
		return
	}
	grant := map[string]any{"id": "g", "tenant": map[string]any{"id": "t"}, "datacenter": map[string]any{"id": "dc"}, "limits": s.limits}
	if s.guarantee["cpuPercent"]+s.guarantee["memoryPercent"] > 0 {
		grant["guarantee"] = s.guarantee
	}
	_ = json.NewEncoder(w).Encode(grant)
}

func TestGuaranteeOfGrant(t *testing.T) {
	needsTerraform(t)
	s := &grantServer{}
	srv := httptest.NewServer(s)
	defer srv.Close()
	with := func(lines string) string {
		return `
provider "muxon" {
  endpoint = "` + srv.URL + `"
  token    = "t"
}

resource "muxon_datacenter_grant" "g" {
  tenant_id     = "t"
  datacenter_id = "dc"
` + lines + `
}
`
	}
	is := func(value string) resource.TestCheckFunc {
		return resource.TestCheckResourceAttr("muxon_datacenter_grant.g", "guaranteed_memory_percent", value)
	}
	wrote := func(want ...string) resource.TestCheckFunc {
		return func(*terraform.State) error {
			got := s.writes
			s.writes = nil
			if !slices.Equal(got, want) {
				return fmt.Errorf("writes %v, want %v", got, want)
			}
			return nil
		}
	}
	resource.UnitTest(t, resource.TestCase{
		ProtoV6ProviderFactories: factories(),
		Steps: []resource.TestStep{
			{Config: with("  guaranteed_memory_percent = 0"), Check: resource.ComposeTestCheckFunc(is("0"), wrote("limits"))},
			// The limit has to be there before the guarantee, and goes after it.
			{Config: with("  max_memory_gb = 100\n  guaranteed_memory_percent = 50"),
				Check: resource.ComposeTestCheckFunc(is("50"), wrote("limits", "guarantee"))},
			{ResourceName: "muxon_datacenter_grant.g", ImportState: true, ImportStateId: "t/dc", ImportStateVerify: true},
			{Config: with("  max_memory_gb = 100\n  guaranteed_memory_percent = 90"),
				ExpectError: regexp.MustCompile(`cannot\s+guarantee\s+this\s+much`)},
			{Config: with(""), Check: resource.ComposeTestCheckFunc(
				resource.TestCheckNoResourceAttr("muxon_datacenter_grant.g", "guaranteed_memory_percent"))},
			{Config: with(""), PlanOnly: true},
		},
	})
}

func TestNewGrantWithAGuaranteeThatDoesNotFitStaysInTheState(t *testing.T) {
	needsTerraform(t)
	s := &grantServer{}
	srv := httptest.NewServer(s)
	defer srv.Close()
	resource.UnitTest(t, resource.TestCase{
		ProtoV6ProviderFactories: factories(),
		Steps: []resource.TestStep{{
			Config: `
provider "muxon" {
  endpoint = "` + srv.URL + `"
  token    = "t"
}

resource "muxon_datacenter_grant" "g" {
  tenant_id                 = "t"
  datacenter_id             = "dc"
  max_memory_gb             = 100
  guaranteed_memory_percent = 100
}
`, ExpectError: regexp.MustCompile(`cannot\s+guarantee\s+this\s+much`),
		}},
	})
	if s.exists {
		t.Error("the grant was forgotten, so it was not destroyed")
	}
}
