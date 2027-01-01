package muxon

import (
	"context"
	"errors"
	"net/http"
)

// ErrNoGuarantees means that the server runs an edition without guarantees.
var ErrNoGuarantees = errors.New("guarantees need Muxon Enterprise, and this server does not have them")

// CapacityAmounts are memory in MB, or CPUs.
type CapacityAmounts struct {
	Installed float64 `json:"installed"`
	// Usable is what VMs can have of it.
	Usable float64 `json:"usable"`
	// Given is what all VMs were given, running or not.
	Given float64 `json:"given"`
	// Limits are the limits of all tenants together.
	Limits               float64 `json:"limits"`
	TenantsWithoutLimit  int64   `json:"tenantsWithoutLimit"`
	LimitsExceedHardware bool    `json:"limitsExceedHardware"`
	// Ratio is how much may be given out for each unit there is. Nil means no limit.
	Ratio *float64 `json:"ratio,omitempty"`
	// Guaranteed and the values after it are nil without Enterprise.
	Guaranteed      *float64 `json:"guaranteed,omitempty"`
	GuaranteedToVMs *float64 `json:"guaranteedToVms,omitempty"`
	Guaranteeable   *float64 `json:"guaranteeable,omitempty"`
}

// CapacitySummary is how much of a datacenter is given out.
type CapacitySummary struct {
	ServerCount  int64           `json:"serverCount"`
	SpareServers int64           `json:"spareServers"`
	Memory       CapacityAmounts `json:"memory"`
	CPU          CapacityAmounts `json:"cpu"`
}

// GrantGuarantee is the part of its limits that a tenant always has.
type GrantGuarantee struct {
	CPUPercent    int64   `json:"cpuPercent"`
	MemoryPercent int64   `json:"memoryPercent"`
	CPUs          float64 `json:"cpus"`
	MemoryMb      int64   `json:"memoryMb"`
	UsedCPUs      float64 `json:"usedCpus"`
	UsedMemoryMb  int64   `json:"usedMemoryMb"`
}

// VMGuarantee is what a VM always has.
type VMGuarantee struct {
	CPUs     float64 `json:"cpus"`
	MemoryMb int64   `json:"memoryMb"`
	// OwnCPUs and OwnMemory say whether it was set for this VM, and is not the share of its tenant.
	OwnCPUs   bool `json:"ownCpus"`
	OwnMemory bool `json:"ownMemory"`
}

// CapacitySettings are changes of a datacenter. What is nil stays as it is.
type CapacitySettings struct {
	MemoryOvercommitAllowed *bool
	// HostMemoryMb is what each server keeps for itself. 0 is the default.
	HostMemoryMb *int64
}

func (c *Client) GetCapacitySummary(ctx context.Context, datacenterID string) (*CapacitySummary, error) {
	var out CapacitySummary
	return &out, c.Do(ctx, get, seg("datacenters", datacenterID, "capacity-summary"), nil, nil, &out)
}

// SetCapacitySettings leaves the other settings of the datacenter as they are.
func (c *Client) SetCapacitySettings(ctx context.Context, datacenterID string, in CapacitySettings) error {
	path := seg("datacenters", datacenterID, "settings")
	var current map[string]any
	if err := c.Do(ctx, get, path, nil, nil, &current); err != nil {
		return err
	}
	if current == nil {
		current = map[string]any{}
	}
	if in.MemoryOvercommitAllowed != nil {
		current["memoryOvercommitAllowed"] = *in.MemoryOvercommitAllowed
	}
	if in.HostMemoryMb != nil {
		current["hostMemoryMb"] = *in.HostMemoryMb
	}
	return c.Do(ctx, http.MethodPut, path, nil, current, nil)
}

func (c *Client) guaranteeCall(ctx context.Context, path string, body, out any) error {
	return c.enterpriseCall(ctx, "compute.guarantees", ErrNoGuarantees, http.MethodPut, path, body, out)
}

// SetGrantGuarantee guarantees a part of the limits of a tenant, in percent.
func (c *Client) SetGrantGuarantee(ctx context.Context, tenantID, datacenterID string, cpuPercent, memoryPercent int64) (*GrantGuarantee, error) {
	var out GrantGuarantee
	return &out, c.guaranteeCall(ctx, tenantPath(tenantID, "datacenters", datacenterID, "guarantee"),
		map[string]any{"cpuPercent": cpuPercent, "memoryPercent": memoryPercent}, &out)
}

// SetVMGuarantee guarantees an amount to a VM. Nil gives it the share of its tenant.
func (c *Client) SetVMGuarantee(ctx context.Context, tenantID, vmID string, cpus *float64, memoryMb *int64) (*VMGuarantee, error) {
	var out VMGuarantee
	return &out, c.guaranteeCall(ctx, vmPath(tenantID, vmID, "guarantee"),
		map[string]any{"cpus": cpus, "memoryMb": memoryMb}, &out)
}
