package cli

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

const tenantID = "11111111-1111-1111-1111-111111111111"

// fake records requests and answers from a table of "METHOD path" to body.
type fake struct {
	url      string
	answers  map[string]string
	requests []string
	bodies   []string
	auth     []string
}

func newFake(t *testing.T, answers map[string]string) *fake {
	t.Helper()
	f := &fake{answers: answers}
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		key := r.Method + " " + strings.TrimPrefix(r.URL.Path, "/api/v1")
		body, _ := io.ReadAll(r.Body)
		f.requests, f.bodies = append(f.requests, key), append(f.bodies, string(body))
		f.auth = append(f.auth, r.Header.Get("Authorization"))
		answer, ok := f.answers[key]
		if !ok {
			w.WriteHeader(http.StatusNotFound)
			return
		}
		_, _ = io.WriteString(w, answer)
	}))
	t.Cleanup(srv.Close)
	f.url = srv.URL
	return f
}

func run(t *testing.T, env map[string]string, stdin string, args ...string) (string, error) {
	t.Helper()
	if env["MUXON_CONFIG"] == "" {
		env["MUXON_CONFIG"] = filepath.Join(t.TempDir(), "config.json")
	}
	var out bytes.Buffer
	cmd := New(func(k string) string { return env[k] }, strings.NewReader(stdin))
	cmd.SetOut(&out)
	cmd.SetErr(&out)
	cmd.SetArgs(args)
	err := cmd.ExecuteContext(context.Background())
	return out.String(), err
}

func TestLoginSavesAPrivateFileAndUsesIt(t *testing.T) {
	f := newFake(t, map[string]string{
		"GET /tenants/mine": `{"total":1,"items":[{"id":"` + tenantID + `","name":"dev"}]}`,
		"GET /tenants":      `{"total":1,"items":[{"id":"` + tenantID + `","name":"dev","status":"active"}]}`,
	})
	env := map[string]string{"MUXON_CONFIG": filepath.Join(t.TempDir(), "c", "config.json")}
	out, err := run(t, env, "mxn_secret\n", "login", "--endpoint", f.url, "--token-stdin")
	if err != nil || !strings.Contains(out, "Your tenants: dev") {
		t.Fatalf("%q %v", out, err)
	}
	info, err := os.Stat(env["MUXON_CONFIG"])
	if err != nil || info.Mode().Perm() != 0o600 {
		t.Fatalf("mode %v %v", info, err)
	}
	out, err = run(t, env, "", "tenant", "list", "-o", "json")
	var tenants []map[string]string
	if err != nil || json.Unmarshal([]byte(out), &tenants) != nil || tenants[0]["name"] != "dev" {
		t.Fatalf("%q %v", out, err)
	}
	if f.auth[len(f.auth)-1] != "Bearer mxn_secret" {
		t.Errorf("authorization %v", f.auth)
	}

	// The saved token is not sent to another server.
	other := newFake(t, nil)
	env["MUXON_ENDPOINT"] = other.url
	if _, err := run(t, env, "", "tenant", "list"); err == nil || !strings.Contains(err.Error(), "no credentials") {
		t.Errorf("unexpected error %v", err)
	}
	if len(other.requests) != 0 {
		t.Errorf("requests %v", other.requests)
	}
	delete(env, "MUXON_ENDPOINT")
	if _, err := run(t, env, "", "logout"); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(env["MUXON_CONFIG"]); !os.IsNotExist(err) {
		t.Error("the login was kept")
	}
}

func TestFailedLoginSavesNothing(t *testing.T) {
	f := newFake(t, nil)
	env := map[string]string{"MUXON_CONFIG": filepath.Join(t.TempDir(), "config.json"), "MUXON_TOKEN": "bad"}
	if _, err := run(t, env, "", "login", "--endpoint", f.url); err == nil {
		t.Fatal("expected an error")
	}
	if _, err := os.Stat(env["MUXON_CONFIG"]); !os.IsNotExist(err) {
		t.Error("a login was saved")
	}
}

func env(f *fake) map[string]string {
	return map[string]string{"MUXON_ENDPOINT": f.url, "MUXON_TOKEN": "t", "MUXON_TENANT": tenantID}
}

func TestNamesAreResolved(t *testing.T) {
	vpcs := "/tenants/" + tenantID + "/vpcs"
	f := newFake(t, map[string]string{
		"GET " + vpcs:             `[{"id":"old","name":"net","status":"DELETING"},{"id":"new","name":"net","status":"ACTIVE"},{"id":"a","name":"two"},{"id":"b","name":"two"}]`,
		"DELETE " + vpcs + "/new": ``,
	})
	if _, err := run(t, env(f), "", "vpc", "delete", "net"); err != nil {
		t.Fatal(err)
	}
	for ref, want := range map[string]string{"two": "2 VPCs are named", "none": "no VPC named"} {
		if _, err := run(t, env(f), "", "vpc", "delete", ref); err == nil || !strings.Contains(err.Error(), want) {
			t.Errorf("%s: %v", ref, err)
		}
	}
}

func TestVMCreateSendsTheRequestAndWaits(t *testing.T) {
	base := "/tenants/" + tenantID
	f := newFake(t, map[string]string{
		"GET " + base + "/datacenters":      `{"total":1,"items":[{"id":"grant","datacenter":{"id":"dc","name":"east"}}]}`,
		"GET " + base + "/compute-profiles": `[{"id":"p1","name":"Small"}]`,
		"POST " + base + "/vms":             `{"id":"vm1","job":{"id":"j1"}}`,
		"GET " + base + "/jobs/j1":          `{"id":"j1","status":"COMPLETED"}`,
		"GET " + base + "/vms/vm1":          `{"id":"vm1","name":"web","status":"ACTIVE","power_state":"ON","ip_addresses":["10.0.0.5"]}`,
	})
	out, err := run(t, env(f), "", "vm", "create", "web", "--datacenter", "east", "--compute-profile", "Small",
		"--disk", "20:fast-ssd", "--disk", "5", "--subnet", "sn", "--security-group", "sg")
	if err != nil || !strings.Contains(out, "10.0.0.5") {
		t.Fatalf("%q %v", out, err)
	}
	var body string
	for i, r := range f.requests {
		if r == "POST "+base+"/vms" {
			body = f.bodies[i]
		}
	}
	want := `{"name":"web","tenant_datacenter_grant_id":"grant","compute_profile_id":"p1","spec":{"storage":{"disks":[{"sizeMb":20480,"storageClass":"fast-ssd"},{"sizeMb":5120}]},"network":{"nics":[{"isPrimary":true,"subnetId":"sn","securityGroupIds":["sg"]}]}}}`
	if body != want {
		t.Errorf("body\n%s\nwant\n%s", body, want)
	}

	f.answers["GET "+base+"/jobs/j1"] = `{"id":"j1","status":"FAILED","errorMessage":"no room"}`
	_, err = run(t, env(f), "", "vm", "create", "web", "--datacenter", "east", "--disk", "1")
	if err == nil || !strings.Contains(err.Error(), "VM vm1 was created but is not ready") || !strings.Contains(err.Error(), "no room") {
		t.Errorf("unexpected error %v", err)
	}
}

func TestInvalidInput(t *testing.T) {
	f := newFake(t, map[string]string{"GET /tenants/" + tenantID + "/datacenters": `[]`})
	for want, args := range map[string][]string{
		"unknown output format": {"tenant", "list", "-o", "yaml"},
		"has no datacenter":     {"vm", "create", "x", "--datacenter", "nowhere"},
		"required flag":         {"vpc", "create", "x"},
		"is not JSON":           {"api", "POST", "/x", "-d", "{"},
		"name a tenant":         {"vpc", "list", "--tenant", ""},
	} {
		e := env(f)
		if want == "name a tenant" {
			delete(e, "MUXON_TENANT")
		}
		if _, err := run(t, e, "", args...); err == nil || !strings.Contains(err.Error(), want) {
			t.Errorf("%v: %v", args, err)
		}
	}
}

func TestParsers(t *testing.T) {
	if lo, hi, err := parsePorts("80-90"); err != nil || *lo != 80 || *hi != 90 {
		t.Error("range")
	}
	for _, bad := range []string{"", "x", "90-80", "70000", "-1"} {
		if _, _, err := parsePorts(bad); err == nil {
			t.Errorf("ports %q accepted", bad)
		}
	}
	for _, bad := range []string{"", "0", "x:ssd"} {
		if _, err := parseDisk(bad); err == nil {
			t.Errorf("disk %q accepted", bad)
		}
	}
}

func TestAPICommand(t *testing.T) {
	f := newFake(t, map[string]string{"GET /storage-classes": `["a"]`})
	out, err := run(t, env(f), "", "api", "get", "/api/v1/storage-classes")
	if err != nil || !strings.Contains(out, `"a"`) {
		t.Fatalf("%q %v", out, err)
	}
}
