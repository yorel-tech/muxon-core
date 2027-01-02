package muxon

import (
	"context"
	"fmt"
	"net/http"
	"net/url"
)

// Disk is a disk of a VM.
type Disk struct {
	SizeMb       int64  `json:"sizeMb"`
	StorageClass string `json:"storageClass,omitempty"`
}

// NIC is a network card of a VM.
type NIC struct {
	IsPrimary        bool     `json:"isPrimary"`
	SubnetID         string   `json:"subnetId,omitempty"`
	SecurityGroupIDs []string `json:"securityGroupIds,omitempty"`
}

// VMSpec is the hardware of a VM.
type VMSpec struct {
	Compute *Compute `json:"compute,omitempty"`
	Storage Storage  `json:"storage"`
	Network *Network `json:"network,omitempty"`
	// Devices of the server. PCI devices, such as GPUs, need Enterprise.
	Devices []Device `json:"devices,omitempty"`
}

// Compute is the size of a VM. A zero value is taken from the compute profile or the template.
type Compute struct {
	CPUs         int64 `json:"cpus,omitempty"`
	MemorySizeMb int64 `json:"memorySizeMb,omitempty"`
	// CPUType is the name of a CPU type of the datacenter (Enterprise).
	CPUType string `json:"cpuType,omitempty"`
	// GuaranteedCPUs and GuaranteedMemoryMb are what the VM always gets (Enterprise). Nil is the share of its tenant.
	GuaranteedCPUs     *float64 `json:"guaranteedCpus,omitempty"`
	GuaranteedMemoryMb *int64   `json:"guaranteedMemoryMb,omitempty"`
}

// Storage is the disks of a VM.
type Storage struct {
	Disks []Disk `json:"disks"`
}

// Network is the network cards of a VM.
type Network struct {
	NICs []NIC `json:"nics"`
}

// VM is a virtual machine. The VM paths use snake_case names.
type VM struct {
	ID            string   `json:"id"`
	Name          string   `json:"name"`
	Description   string   `json:"description,omitempty"`
	Status        string   `json:"status"`
	PowerState    string   `json:"power_state,omitempty"`
	GrantID       string   `json:"tenant_datacenter_grant_id,omitempty"`
	Datacenter    string   `json:"datacenter_name,omitempty"`
	ContentItemID string   `json:"content_item_id,omitempty"`
	IPAddresses   []string `json:"ip_addresses,omitempty"`
	Spec          *VMSpec  `json:"spec,omitempty"`
	// Devices are those of the server that the VM has. Only GetVM gives them.
	Devices []VMDevice `json:"devices,omitempty"`
	// Backup is nil in an edition without backups.
	Backup *VMBackupSummary `json:"backup,omitempty"`
	// PlacementGroup is nil when the VM is in none.
	PlacementGroup *VMPlacementGroup `json:"placement_group,omitempty"`
	// MoveWhileRunning is nil if the server is older than moves. It is always false with devices.
	MoveWhileRunning *bool `json:"moveWhileRunning,omitempty"`
	// MoveWaiting means that the VM moves to another server when it is next stopped.
	MoveWaiting bool `json:"moveWaiting,omitempty"`
	// Guarantee is nil when the tenant has no guaranteed share.
	Guarantee *VMGuarantee `json:"guarantee,omitempty"`
}

// OwnGuarantee is what was guaranteed to this VM. Nil is the share of its tenant.
func (v *VM) OwnGuarantee() (cpus *float64, memoryMb *int64) {
	if v.Spec == nil || v.Spec.Compute == nil {
		return nil, nil
	}
	return v.Spec.Compute.GuaranteedCPUs, v.Spec.Compute.GuaranteedMemoryMb
}

// VMDevice is a device of the server that a VM has for itself.
type VMDevice struct {
	// Slot names the device when it is removed.
	Slot int64  `json:"slot"`
	Type string `json:"type"`
	// Kind is PCI or USB.
	Kind string `json:"kind"`
	// State is "adding" or "removing", or empty.
	State string `json:"state,omitempty"`
}

// VMCreate asks for a new VM.
type VMCreate struct {
	Name             string `json:"name"`
	Description      string `json:"description,omitempty"`
	GrantID          string `json:"tenant_datacenter_grant_id"`
	StackID          string `json:"stackId,omitempty"`
	ContentItemID    string `json:"content_item_id,omitempty"`
	ComputeProfileID string `json:"compute_profile_id,omitempty"`
	Spec             VMSpec `json:"spec"`
	// ApprovalNote is for whoever approves the request, if an approval rule holds it.
	ApprovalNote string `json:"approval_note,omitempty"`
	// BackupPolicyID needs Enterprise. The default of the tenant applies when it is empty.
	BackupPolicyID   string `json:"backup_policy_id,omitempty"`
	PlacementGroupID string `json:"placement_group_id,omitempty"`
	// MoveWhileRunning is allowed when it is nil, unless the VM has devices.
	MoveWhileRunning *bool `json:"moveWhileRunning,omitempty"`
}

// Job is work the server does after it has accepted a request.
type Job struct {
	ID           string `json:"id"`
	Type         string `json:"jobType"`
	Status       string `json:"status"`
	EntityName   string `json:"entityName,omitempty"`
	ErrorMessage string `json:"errorMessage,omitempty"`
}

func vmPath(tenantID string, more ...string) string {
	return seg(append([]string{"tenants", tenantID, "vms"}, more...)...)
}

func (c *Client) ListVMs(ctx context.Context, tenantID string) ([]VM, error) {
	return list[VM](ctx, c, vmPath(tenantID), nil, "per_page")
}

func (c *Client) GetVM(ctx context.Context, tenantID, id string) (*VM, error) {
	var out VM
	return &out, c.Do(ctx, get, vmPath(tenantID, id), nil, nil, &out)
}

// CreateVM asks for a VM and returns its ID and the job that builds it. The error is a *HeldError if
// the request waits for approval, and then there is no VM.
func (c *Client) CreateVM(ctx context.Context, tenantID string, req VMCreate) (vmID, jobID string, err error) {
	var out struct {
		ID       string     `json:"id"`
		Job      *Job       `json:"job"`
		Approval *HeldError `json:"approval"`
	}
	if err := c.Do(ctx, post, vmPath(tenantID), nil, req, &out); err != nil {
		return "", "", err
	}
	if out.Approval != nil {
		return "", "", out.Approval
	}
	if out.Job != nil {
		jobID = out.Job.ID
	}
	return out.ID, jobID, nil
}

// SetVMDescription changes the description of a VM.
func (c *Client) SetVMDescription(ctx context.Context, tenantID, id, description string) error {
	return c.Do(ctx, http.MethodPatch, vmPath(tenantID, id), nil, map[string]any{"description": description}, nil)
}

func (c *Client) vmOperation(ctx context.Context, method, path string, body any) (jobID string, err error) {
	var out struct {
		OperationID string     `json:"operation_id"`
		Approval    *HeldError `json:"approval"`
	}
	if err := c.Do(ctx, method, path, nil, body, &out); err != nil {
		return "", err
	}
	if out.Approval != nil {
		return "", out.Approval
	}
	return out.OperationID, nil
}

// AddVMDevice gives a VM one device of a type and returns the job. A PCI device needs a stopped VM. The
// error is a *HeldError if the request waits for approval, and then there is no job.
func (c *Client) AddVMDevice(ctx context.Context, tenantID, id, deviceType, approvalNote string) (string, error) {
	body := struct {
		Type         string `json:"type"`
		ApprovalNote string `json:"approvalNote,omitempty"`
	}{deviceType, approvalNote}
	return c.vmOperation(ctx, post, vmPath(tenantID, id, "devices"), body)
}

// RemoveVMDevice takes a device from a VM and returns the job. A PCI device needs a stopped VM.
func (c *Client) RemoveVMDevice(ctx context.Context, tenantID, id string, slot int64) (string, error) {
	return c.vmOperation(ctx, http.MethodDelete, vmPath(tenantID, id, "devices", fmt.Sprint(slot)), nil)
}

// DeleteVM asks for the removal of a VM and returns the job that removes it.
func (c *Client) DeleteVM(ctx context.Context, tenantID, id string) (string, error) {
	return c.vmOperation(ctx, http.MethodDelete, vmPath(tenantID, id), nil)
}

// VMActions are the power operations of VMAction.
var VMActions = []string{"start", "stop", "restart", "suspend", "resume"}

// VMAction runs a power operation and returns its job.
func (c *Client) VMAction(ctx context.Context, tenantID, id, action string) (string, error) {
	return c.vmOperation(ctx, post, vmPath(tenantID, id, action), nil)
}

func (c *Client) ListJobs(ctx context.Context, tenantID, entityID string) ([]Job, error) {
	q := url.Values{}
	if entityID != "" {
		q.Set("entityId", entityID)
	}
	var out struct {
		Jobs []Job `json:"jobs"`
	}
	return out.Jobs, c.Do(ctx, get, seg("tenants", tenantID, "jobs"), q, nil, &out)
}

func (c *Client) GetJob(ctx context.Context, tenantID, id string) (*Job, error) {
	var out Job
	return &out, c.Do(ctx, get, seg("tenants", tenantID, "jobs", id), nil, nil, &out)
}

// WaitForJob returns when the job has finished. A job that did not succeed is an error.
func (c *Client) WaitForJob(ctx context.Context, tenantID, jobID string) error {
	if jobID == "" {
		return nil
	}
	return c.poll(ctx, func() (bool, error) {
		job, err := c.GetJob(ctx, tenantID, jobID)
		if err != nil {
			return false, err
		}
		switch job.Status {
		case "COMPLETED":
			return true, nil
		case "FAILED", "CANCELLED":
			return false, fmt.Errorf("job %s (%s) %s: %s", job.ID, job.Type, job.Status, job.ErrorMessage)
		}
		return false, nil
	})
}
