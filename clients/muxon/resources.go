package muxon

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/url"
	"strings"
	"time"
)

const (
	get  = http.MethodGet
	post = http.MethodPost
)

func seg(parts ...string) string {
	var b strings.Builder
	for _, p := range parts {
		b.WriteByte('/')
		b.WriteString(url.PathEscape(p))
	}
	return b.String()
}

// Ref is a short reference to another object.
type Ref struct {
	ID   string `json:"id"`
	Name string `json:"name,omitempty"`
}

// Tenant is an organisation.
type Tenant struct {
	ID          string `json:"id"`
	Name        string `json:"name"`
	DisplayName string `json:"displayName,omitempty"`
	Status      string `json:"status,omitempty"`
}

// Datacenter is a pool of provider capacity.
type Datacenter struct {
	ID          string `json:"id"`
	Name        string `json:"name"`
	Description string `json:"description,omitempty"`
}

// ComputeProfile is a named VM size.
type ComputeProfile struct {
	ID          string `json:"id"`
	Name        string `json:"name"`
	Description string `json:"description,omitempty"`
}

// Limits are the quotas of a grant. A nil value means no limit.
type Limits struct {
	MaxCpus              *int64           `json:"maxCpus,omitempty"`
	MaxMemoryGb          *int64           `json:"maxMemoryGb,omitempty"`
	MaxStorageGb         *int64           `json:"maxStorageGb,omitempty"`
	MaxVms               *int64           `json:"maxVms,omitempty"`
	MaxVolumes           *int64           `json:"maxVolumes,omitempty"`
	MaxLoadBalancers     *int64           `json:"maxLoadBalancers,omitempty"`
	StorageClassLimitsGb map[string]int64 `json:"storageClassLimitsGb,omitempty"`
	// Devices is how many devices of each type the VMs can have. A type that is left out has none.
	Devices map[string]int64 `json:"devices,omitempty"`
}

// Grant gives a tenant access to a datacenter.
type Grant struct {
	ID         string  `json:"id"`
	Tenant     Ref     `json:"tenant"`
	Datacenter Ref     `json:"datacenter"`
	Access     bool    `json:"access"`
	Limits     *Limits `json:"limits,omitempty"`
	// Guarantee is nil when nothing is guaranteed.
	Guarantee *GrantGuarantee `json:"guarantee,omitempty"`
}

// VPC is a tenant's routing domain.
type VPC struct {
	ID          string `json:"id"`
	Name        string `json:"name"`
	CIDR        string `json:"cidr"`
	Description string `json:"description,omitempty"`
	Status      string `json:"status,omitempty"`
}

// Subnet is a part of a VPC in one datacenter.
type Subnet struct {
	ID               string   `json:"id"`
	VPCID            string   `json:"vpcId"`
	DatacenterID     string   `json:"datacenterId"`
	Name             string   `json:"name"`
	CIDR             string   `json:"cidr"`
	GatewayIP        string   `json:"gatewayIp,omitempty"`
	DNSServers       []string `json:"dnsServers,omitempty"`
	Public           bool     `json:"public"`
	AvailabilityZone string   `json:"availabilityZone,omitempty"`
	Status           string   `json:"status,omitempty"`
}

// UnmarshalJSON also reads servers that nest the datacenter instead of naming its ID.
func (s *Subnet) UnmarshalJSON(data []byte) error {
	type plain Subnet
	var v struct {
		plain
		Datacenter *Ref `json:"datacenter"`
		VPC        *Ref `json:"vpc"`
	}
	if err := json.Unmarshal(data, &v); err != nil {
		return err
	}
	*s = Subnet(v.plain)
	if s.DatacenterID == "" && v.Datacenter != nil {
		s.DatacenterID = v.Datacenter.ID
	}
	if s.VPCID == "" && v.VPC != nil {
		s.VPCID = v.VPC.ID
	}
	return nil
}

// SecurityGroup is a set of firewall rules in a VPC.
type SecurityGroup struct {
	ID          string `json:"id"`
	Name        string `json:"name"`
	Description string `json:"description,omitempty"`
}

// SecurityGroupRule allows traffic.
type SecurityGroupRule struct {
	ID                    string `json:"id,omitempty"`
	Direction             string `json:"direction"`
	Protocol              string `json:"protocol"`
	PortRangeMin          *int64 `json:"portRangeMin,omitempty"`
	PortRangeMax          *int64 `json:"portRangeMax,omitempty"`
	CIDR                  string `json:"cidr,omitempty"`
	SourceSecurityGroupID string `json:"sourceSecurityGroupId,omitempty"`
}

// Stack groups the workloads of an application in one datacenter.
type Stack struct {
	ID          string `json:"id"`
	Name        string `json:"name"`
	Description string `json:"description,omitempty"`
	Status      string `json:"status,omitempty"`
}

// Deleting says whether a VPC or stack was deleted. The server keeps such rows.
func Deleting(status string) bool { return status == "DELETING" || status == "DELETED" }

// Tenants

func (c *Client) ListTenants(ctx context.Context) ([]Tenant, error) {
	return list[Tenant](ctx, c, "/tenants", nil, "perPage")
}

// MyTenants lists the tenants the caller has a role in.
func (c *Client) MyTenants(ctx context.Context) ([]Tenant, error) {
	return list[Tenant](ctx, c, "/tenants/mine", nil, "perPage")
}

func (c *Client) GetTenant(ctx context.Context, id string) (*Tenant, error) {
	var out Tenant
	return &out, c.Do(ctx, get, seg("tenants", id), nil, nil, &out)
}

func (c *Client) CreateTenant(ctx context.Context, name, displayName string) (*Tenant, error) {
	body := map[string]any{"name": name}
	if displayName != "" {
		body["displayName"] = displayName
	}
	var out Tenant
	return &out, c.Do(ctx, post, "/tenants", nil, body, &out)
}

func (c *Client) UpdateTenant(ctx context.Context, id, displayName string) (*Tenant, error) {
	var out Tenant
	return &out, c.Do(ctx, http.MethodPatch, seg("tenants", id), nil, map[string]any{"displayName": displayName}, &out)
}

func (c *Client) DeleteTenant(ctx context.Context, id string) error {
	return c.Do(ctx, http.MethodDelete, seg("tenants", id), nil, nil, nil)
}

// Datacenters, compute profiles and grants

func (c *Client) ListDatacenters(ctx context.Context) ([]Datacenter, error) {
	return list[Datacenter](ctx, c, "/datacenters", nil, "perPage")
}

func (c *Client) ListComputeProfiles(ctx context.Context, tenantID string) ([]ComputeProfile, error) {
	return list[ComputeProfile](ctx, c, seg("tenants", tenantID, "compute-profiles"), nil, "perPage")
}

func (c *Client) ListGrants(ctx context.Context, tenantID string) ([]Grant, error) {
	return list[Grant](ctx, c, seg("tenants", tenantID, "datacenters"), nil, "perPage")
}

func (c *Client) GetGrant(ctx context.Context, tenantID, datacenterID string) (*Grant, error) {
	var out Grant
	return &out, c.Do(ctx, get, seg("tenants", tenantID, "datacenters", datacenterID), nil, nil, &out)
}

func (c *Client) CreateGrant(ctx context.Context, tenantID, datacenterID string, limits *Limits) (*Grant, error) {
	body := map[string]any{"tenantId": tenantID, "datacenterId": datacenterID}
	if limits != nil {
		body["limits"] = limits
	}
	var out Grant
	return &out, c.Do(ctx, post, seg("tenants", tenantID, "datacenters"), nil, body, &out)
}

// UpdateGrantLimits replaces the limits and leaves the rest of the grant as it is.
func (c *Client) UpdateGrantLimits(ctx context.Context, tenantID, datacenterID string, limits *Limits) (*Grant, error) {
	path := seg("tenants", tenantID, "datacenters", datacenterID)
	var current map[string]any
	if err := c.Do(ctx, get, path, nil, nil, &current); err != nil {
		return nil, err
	}
	if limits == nil {
		limits = &Limits{}
	}
	current["limits"] = limits
	var out Grant
	return &out, c.Do(ctx, http.MethodPut, path, nil, current, &out)
}

func (c *Client) DeleteGrant(ctx context.Context, tenantID, datacenterID string) error {
	return c.Do(ctx, http.MethodDelete, seg("tenants", tenantID, "datacenters", datacenterID), nil, nil, nil)
}

// VPCs

func (c *Client) ListVPCs(ctx context.Context, tenantID string) ([]VPC, error) {
	return list[VPC](ctx, c, seg("tenants", tenantID, "vpcs"), nil, "perPage")
}

func (c *Client) GetVPC(ctx context.Context, tenantID, id string) (*VPC, error) {
	var out VPC
	return &out, c.Do(ctx, get, seg("tenants", tenantID, "vpcs", id), nil, nil, &out)
}

func (c *Client) CreateVPC(ctx context.Context, tenantID string, vpc VPC) (*VPC, error) {
	body := map[string]any{"name": vpc.Name, "cidr": vpc.CIDR, "description": vpc.Description}
	var out VPC
	return &out, c.Do(ctx, post, seg("tenants", tenantID, "vpcs"), nil, body, &out)
}

func (c *Client) UpdateVPC(ctx context.Context, tenantID, id, name, description string) (*VPC, error) {
	var out VPC
	return &out, c.Do(ctx, http.MethodPut, seg("tenants", tenantID, "vpcs", id), nil,
		map[string]any{"name": name, "description": description}, &out)
}

func (c *Client) DeleteVPC(ctx context.Context, tenantID, id string) error {
	return c.Do(ctx, http.MethodDelete, seg("tenants", tenantID, "vpcs", id), nil, nil, nil)
}

// Subnets

func (c *Client) ListSubnets(ctx context.Context, tenantID, vpcID string) ([]Subnet, error) {
	return list[Subnet](ctx, c, seg("tenants", tenantID, "vpcs", vpcID, "subnets"), nil, "perPage")
}

func (c *Client) GetSubnet(ctx context.Context, tenantID, vpcID, id string) (*Subnet, error) {
	var out Subnet
	return &out, c.Do(ctx, get, seg("tenants", tenantID, "vpcs", vpcID, "subnets", id), nil, nil, &out)
}

func (c *Client) CreateSubnet(ctx context.Context, tenantID, vpcID string, s Subnet) (*Subnet, error) {
	body := map[string]any{"name": s.Name, "cidr": s.CIDR, "datacenterId": s.DatacenterID, "public": s.Public}
	if s.GatewayIP != "" {
		body["gatewayIp"] = s.GatewayIP
	}
	if len(s.DNSServers) > 0 {
		body["dnsServers"] = s.DNSServers
	}
	if s.AvailabilityZone != "" {
		body["availabilityZone"] = s.AvailabilityZone
	}
	var out Subnet
	return &out, c.Do(ctx, post, seg("tenants", tenantID, "vpcs", vpcID, "subnets"), nil, body, &out)
}

// DeleteSubnet starts the removal and returns when the subnet is gone.
func (c *Client) DeleteSubnet(ctx context.Context, tenantID, vpcID, id string) error {
	err := c.Do(ctx, http.MethodDelete, seg("tenants", tenantID, "vpcs", vpcID, "subnets", id), nil, nil, nil)
	if err != nil {
		return err
	}
	return c.poll(ctx, func() (bool, error) {
		s, err := c.GetSubnet(ctx, tenantID, vpcID, id)
		switch {
		case IsNotFound(err):
			return true, nil
		case err != nil:
			return false, err
		case s.Status == "ERROR":
			return false, fmt.Errorf("the subnet could not be removed: its status is ERROR")
		}
		return false, nil
	})
}

// Security groups

func (c *Client) sgPath(tenantID, vpcID string, more ...string) string {
	return seg(append([]string{"tenants", tenantID, "vpcs", vpcID, "security-groups"}, more...)...)
}

func (c *Client) ListSecurityGroups(ctx context.Context, tenantID, vpcID string) ([]SecurityGroup, error) {
	return list[SecurityGroup](ctx, c, c.sgPath(tenantID, vpcID), nil, "perPage")
}

func (c *Client) GetSecurityGroup(ctx context.Context, tenantID, vpcID, id string) (*SecurityGroup, error) {
	var out SecurityGroup
	return &out, c.Do(ctx, get, c.sgPath(tenantID, vpcID, id), nil, nil, &out)
}

func (c *Client) CreateSecurityGroup(ctx context.Context, tenantID, vpcID, name, description string) (*SecurityGroup, error) {
	var out SecurityGroup
	return &out, c.Do(ctx, post, c.sgPath(tenantID, vpcID), nil,
		map[string]any{"name": name, "description": description}, &out)
}

func (c *Client) DeleteSecurityGroup(ctx context.Context, tenantID, vpcID, id string) error {
	return c.Do(ctx, http.MethodDelete, c.sgPath(tenantID, vpcID, id), nil, nil, nil)
}

func (c *Client) ListSecurityGroupRules(ctx context.Context, tenantID, vpcID, groupID string) ([]SecurityGroupRule, error) {
	return list[SecurityGroupRule](ctx, c, c.sgPath(tenantID, vpcID, groupID, "rules"), nil, "perPage")
}

// GetSecurityGroupRule finds a rule in its group, as the API has no call for a single rule.
func (c *Client) GetSecurityGroupRule(ctx context.Context, tenantID, vpcID, groupID, id string) (*SecurityGroupRule, error) {
	rules, err := c.ListSecurityGroupRules(ctx, tenantID, vpcID, groupID)
	if err != nil {
		return nil, err
	}
	for _, r := range rules {
		if r.ID == id {
			return &r, nil
		}
	}
	return nil, fmt.Errorf("security group rule %s: %w", id, ErrNotFound)
}

func (c *Client) CreateSecurityGroupRule(ctx context.Context, tenantID, vpcID, groupID string, rule SecurityGroupRule) (*SecurityGroupRule, error) {
	var out SecurityGroupRule
	return &out, c.Do(ctx, post, c.sgPath(tenantID, vpcID, groupID, "rules"), nil, rule, &out)
}

func (c *Client) DeleteSecurityGroupRule(ctx context.Context, tenantID, vpcID, groupID, id string) error {
	return c.Do(ctx, http.MethodDelete, c.sgPath(tenantID, vpcID, groupID, "rules", id), nil, nil, nil)
}

// Stacks

func stackPath(tenantID, datacenterID string, more ...string) string {
	return seg(append([]string{"tenants", tenantID, "datacenters", datacenterID, "stacks"}, more...)...)
}

func (c *Client) ListStacks(ctx context.Context, tenantID, datacenterID string) ([]Stack, error) {
	return list[Stack](ctx, c, stackPath(tenantID, datacenterID), nil, "perPage")
}

func (c *Client) GetStack(ctx context.Context, tenantID, datacenterID, id string) (*Stack, error) {
	var out Stack
	return &out, c.Do(ctx, get, stackPath(tenantID, datacenterID, id), nil, nil, &out)
}

func (c *Client) CreateStack(ctx context.Context, tenantID, datacenterID, name, description string) (*Stack, error) {
	var out Stack
	return &out, c.Do(ctx, post, stackPath(tenantID, datacenterID), nil,
		map[string]any{"name": name, "description": description}, &out)
}

func (c *Client) UpdateStack(ctx context.Context, tenantID, datacenterID, id, name, description string) (*Stack, error) {
	var out Stack
	return &out, c.Do(ctx, http.MethodPut, stackPath(tenantID, datacenterID, id), nil,
		map[string]any{"name": name, "description": description}, &out)
}

func (c *Client) DeleteStack(ctx context.Context, tenantID, datacenterID, id string) error {
	return c.Do(ctx, http.MethodDelete, stackPath(tenantID, datacenterID, id), nil, nil, nil)
}

func (c *Client) poll(ctx context.Context, done func() (bool, error)) error {
	for {
		ok, err := done()
		if err != nil || ok {
			return err
		}
		select {
		case <-ctx.Done():
			return fmt.Errorf("gave up waiting: %w", ctx.Err())
		case <-time.After(c.PollInterval):
		}
	}
}
