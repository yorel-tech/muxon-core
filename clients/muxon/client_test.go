package muxon

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func serve(t *testing.T, h http.HandlerFunc) (*Client, *httptest.Server) {
	t.Helper()
	srv := httptest.NewServer(h)
	t.Cleanup(srv.Close)
	c, err := New(Config{Endpoint: srv.URL, Token: "mxn_test"})
	if err != nil {
		t.Fatal(err)
	}
	c.PollInterval = time.Millisecond
	return c, srv
}

func TestNewRejectsBadConfiguration(t *testing.T) {
	for name, cfg := range map[string]Config{
		"no endpoint":     {Token: "t"},
		"not a URL":       {Endpoint: "muxon.example.com", Token: "t"},
		"no credentials":  {Endpoint: "https://m"},
		"half an account": {Endpoint: "https://m", ClientID: "ci"},
		"bad CA":          {Endpoint: "https://m", Token: "t", CACertificate: []byte("x")},
	} {
		if _, err := New(cfg); err == nil {
			t.Errorf("%s: expected an error", name)
		}
	}
}

func TestDoSendsTheTokenAndReadsErrors(t *testing.T) {
	c, _ := serve(t, func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "Bearer mxn_test" || r.URL.Path != "/api/v1/tenants/t%2F1" && r.URL.EscapedPath() != "/api/v1/tenants/t%2F1" {
			t.Errorf("unexpected request %s %s", r.URL.EscapedPath(), r.Header.Get("Authorization"))
		}
		w.WriteHeader(http.StatusNotFound)
		_, _ = io.WriteString(w, `{"code":"RESOURCE_NOT_FOUND","message":"no tenant"}`)
	})
	_, err := c.GetTenant(context.Background(), "t/1")
	if !IsNotFound(err) || !strings.Contains(err.Error(), "404 RESOURCE_NOT_FOUND: no tenant") {
		t.Fatalf("unexpected error %v", err)
	}
}

func TestRedirectsAreNotFollowed(t *testing.T) {
	c, _ := serve(t, func(w http.ResponseWriter, r *http.Request) {
		if strings.HasPrefix(r.URL.Path, "/elsewhere") {
			t.Error("the redirect was followed")
		}
		http.Redirect(w, r, "/elsewhere", http.StatusFound)
	})
	if _, err := c.ListTenants(context.Background()); err == nil {
		t.Fatal("expected an error")
	}
}

func TestListReadsEveryPageAndPlainArrays(t *testing.T) {
	c, _ := serve(t, func(w http.ResponseWriter, r *http.Request) {
		if strings.HasSuffix(r.URL.Path, "/tenants") {
			page := r.URL.Query().Get("page")
			fmt.Fprintf(w, `{"total":2,"items":[{"id":"%s","name":"n%s"}]}`, page, page)
			return
		}
		_, _ = io.WriteString(w, `[{"id":"v","name":"net"}]`)
	})
	tenants, err := c.ListTenants(context.Background())
	if err != nil || len(tenants) != 2 || tenants[1].Name != "n2" {
		t.Fatalf("tenants %v, %v", tenants, err)
	}
	vpcs, err := c.ListVPCs(context.Background(), "t")
	if err != nil || len(vpcs) != 1 || vpcs[0].Name != "net" {
		t.Fatalf("vpcs %v, %v", vpcs, err)
	}
}

func TestServiceAccountSignsInOnce(t *testing.T) {
	tokens := 0
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/token" {
			tokens++
			if r.PostFormValue("grant_type") != "client_credentials" || r.PostFormValue("client_secret") != "s" {
				w.WriteHeader(http.StatusUnauthorized)
				_, _ = io.WriteString(w, `{"error":"invalid_client"}`)
				return
			}
			_, _ = io.WriteString(w, `{"access_token":"jwt","expires_in":300}`)
			return
		}
		if r.Header.Get("Authorization") != "Bearer jwt" {
			t.Errorf("authorization %q", r.Header.Get("Authorization"))
		}
		_, _ = io.WriteString(w, `[]`)
	}))
	defer srv.Close()
	cfg := Config{Endpoint: srv.URL, ClientID: "ci", ClientSecret: "s", TokenURL: srv.URL + "/token"}
	c, err := New(cfg)
	if err != nil {
		t.Fatal(err)
	}
	for range 2 {
		if _, err := c.ListTenants(context.Background()); err != nil {
			t.Fatal(err)
		}
	}
	if tokens != 1 {
		t.Errorf("%d token requests", tokens)
	}
	cfg.ClientSecret = "wrong"
	c, _ = New(cfg)
	if _, err := c.ListTenants(context.Background()); err == nil || !strings.Contains(err.Error(), "invalid_client") {
		t.Errorf("unexpected error %v", err)
	}
}

func TestWaitForJob(t *testing.T) {
	calls := 0
	c, _ := serve(t, func(w http.ResponseWriter, r *http.Request) {
		calls++
		status := "RUNNING"
		if calls > 2 {
			status = "COMPLETED"
		}
		if strings.HasSuffix(r.URL.Path, "/bad") {
			status = "FAILED"
		}
		_ = json.NewEncoder(w).Encode(Job{ID: "j", Type: "VM_CREATE", Status: status, ErrorMessage: "no room"})
	})
	if err := c.WaitForJob(context.Background(), "t", "good"); err != nil || calls != 3 {
		t.Fatalf("%v after %d calls", err, calls)
	}
	if err := c.WaitForJob(context.Background(), "t", "bad"); err == nil || !strings.Contains(err.Error(), "no room") {
		t.Fatalf("unexpected error %v", err)
	}
	if err := c.WaitForJob(context.Background(), "t", ""); err != nil {
		t.Fatal(err)
	}
}

func TestDeleteSubnetWaitsUntilItIsGone(t *testing.T) {
	gets, status := 0, "DELETING"
	c, _ := serve(t, func(w http.ResponseWriter, r *http.Request) {
		if r.Method == http.MethodDelete {
			w.WriteHeader(http.StatusNoContent)
			return
		}
		gets++
		if gets > 2 {
			w.WriteHeader(http.StatusNotFound)
			return
		}
		fmt.Fprintf(w, `{"id":"s","status":%q}`, status)
	})
	if err := c.DeleteSubnet(context.Background(), "t", "v", "s"); err != nil || gets != 3 {
		t.Fatalf("%v after %d reads", err, gets)
	}
	gets, status = 0, "ERROR"
	if err := c.DeleteSubnet(context.Background(), "t", "v", "s"); err == nil {
		t.Fatal("expected an error")
	}
	// A server that never finishes is given up on.
	status = "DELETING"
	gets = -1_000_000
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Millisecond)
	defer cancel()
	if err := c.DeleteSubnet(ctx, "t", "v", "s"); err == nil {
		t.Fatal("expected a timeout")
	}
}

func TestSubnetReadsNestedReferences(t *testing.T) {
	var s Subnet
	if err := json.Unmarshal([]byte(`{"id":"s","datacenter":{"id":"d"},"vpc":{"id":"v"}}`), &s); err != nil {
		t.Fatal(err)
	}
	if s.DatacenterID != "d" || s.VPCID != "v" {
		t.Errorf("%+v", s)
	}
}

func TestUpdateGrantLimitsKeepsTheRestOfTheGrant(t *testing.T) {
	c, _ := serve(t, func(w http.ResponseWriter, r *http.Request) {
		if r.Method == http.MethodPut {
			body, _ := io.ReadAll(r.Body)
			for _, want := range []string{`"enabledFeatures":["x"]`, `"maxVms":3`} {
				if !strings.Contains(string(body), want) {
					t.Errorf("body %s lacks %s", body, want)
				}
			}
			if strings.Contains(string(body), "maxCpus") {
				t.Errorf("an unset limit was sent: %s", body)
			}
		}
		_, _ = io.WriteString(w, `{"id":"g","enabledFeatures":["x"],"limits":{"maxCpus":8}}`)
	})
	three := int64(3)
	if _, err := c.UpdateGrantLimits(context.Background(), "t", "d", &Limits{MaxVms: &three}); err != nil {
		t.Fatal(err)
	}
}

func TestListApprovalsReadsEveryPage(t *testing.T) {
	var queries []string
	c, _ := serve(t, func(w http.ResponseWriter, r *http.Request) {
		queries = append(queries, r.URL.Path+"?"+r.URL.RawQuery)
		_, _ = fmt.Fprintf(w, `{"total":2,"items":[{"id":"%s"}]}`, r.URL.Query().Get("page"))
	})
	all, err := c.ListApprovals(context.Background(), "t", ApprovalFilter{Status: "waiting", Mine: true})
	if err != nil || len(all) != 2 || all[0].ID != "0" || all[1].ID != "1" {
		t.Fatalf("%v %v", all, err)
	}
	if want := "/api/v1/tenants/t/approval-requests?mine=true&page=0&size=200&status=WAITING"; queries[0] != want {
		t.Errorf("asked for %s", queries[0])
	}
}
