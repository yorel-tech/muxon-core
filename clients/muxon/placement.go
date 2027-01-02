package muxon

import (
	"context"
	"fmt"
	"net/http"
)

// Device asks for devices of the server, such as GPUs.
type Device struct {
	// Type is the name of a device type of the datacenter.
	Type  string `json:"type"`
	Count int64  `json:"count,omitempty"`
}

// VMPlacementGroup is the group of a VM.
type VMPlacementGroup struct {
	ID   string `json:"id"`
	Name string `json:"name"`
	// State is MET, NOT_MET or UNKNOWN.
	State string `json:"state,omitempty"`
}

// Named is an object that is only shown by its name.
type Named struct {
	ID   string `json:"id"`
	Name string `json:"name"`
}

// PlacementGroup keeps VMs of one datacenter on different servers, or on one.
type PlacementGroup struct {
	ID   string `json:"id"`
	Name string `json:"name"`
	// Rule is APART or TOGETHER.
	Rule string `json:"rule"`
	// Strength is REQUIRED or PREFERRED.
	Strength string  `json:"strength"`
	State    string  `json:"state"`
	VMs      []Named `json:"vms"`
}

// PlacementGroupInput is what can be set on a placement group.
type PlacementGroupInput struct {
	Name     string `json:"name"`
	Rule     string `json:"rule"`
	Strength string `json:"strength,omitempty"`
}

func (c *Client) groupCall(ctx context.Context, method, tenantID, datacenterID string, body, out any, more ...string) error {
	path := tenantPath(tenantID, append([]string{"datacenters", datacenterID, "placement-groups"}, more...)...)
	return c.Do(ctx, method, path, nil, body, out)
}

func (c *Client) ListPlacementGroups(ctx context.Context, tenantID, datacenterID string) ([]PlacementGroup, error) {
	var out []PlacementGroup
	return out, c.groupCall(ctx, get, tenantID, datacenterID, nil, &out)
}

func (c *Client) GetPlacementGroup(ctx context.Context, tenantID, datacenterID, id string) (*PlacementGroup, error) {
	var out PlacementGroup
	return &out, c.groupCall(ctx, get, tenantID, datacenterID, nil, &out, id)
}

func (c *Client) CreatePlacementGroup(ctx context.Context, tenantID, datacenterID string, in PlacementGroupInput) (*PlacementGroup, error) {
	var out PlacementGroup
	return &out, c.groupCall(ctx, post, tenantID, datacenterID, in, &out)
}

func (c *Client) UpdatePlacementGroup(ctx context.Context, tenantID, datacenterID, id string, in PlacementGroupInput) (*PlacementGroup, error) {
	var out PlacementGroup
	return &out, c.groupCall(ctx, http.MethodPut, tenantID, datacenterID, in, &out, id)
}

func (c *Client) DeletePlacementGroup(ctx context.Context, tenantID, datacenterID, id string) error {
	return c.groupCall(ctx, http.MethodDelete, tenantID, datacenterID, nil, nil, id)
}

// SetVMPlacementGroup puts a VM into another group. An empty ID takes it out of the one that it is in.
// The VM stays on its server.
func (c *Client) SetVMPlacementGroup(ctx context.Context, tenantID string, vm *VM, groupID string) error {
	method, group := http.MethodPut, groupID
	if groupID == "" {
		if vm.PlacementGroup == nil {
			return nil
		}
		method, group = http.MethodDelete, vm.PlacementGroup.ID
	}
	datacenterID, err := c.DatacenterOfVM(ctx, tenantID, vm)
	if err != nil {
		return err
	}
	return c.groupCall(ctx, method, tenantID, datacenterID, nil, nil, group, "vms", vm.ID)
}

// DatacenterOfVM returns the ID of the datacenter that a VM is in.
func (c *Client) DatacenterOfVM(ctx context.Context, tenantID string, vm *VM) (string, error) {
	grants, err := c.ListGrants(ctx, tenantID)
	if err != nil {
		return "", err
	}
	for _, g := range grants {
		if g.ID == vm.GrantID {
			return g.Datacenter.ID, nil
		}
	}
	return "", fmt.Errorf("the tenant has no access to the datacenter of the VM %s", vm.Name)
}
