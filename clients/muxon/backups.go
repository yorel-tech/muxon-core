package muxon

import (
	"context"
	"errors"
	"net/http"
	"slices"
	"strings"
	"time"
)

// ErrNoBackups means that the server runs an edition without backups.
var ErrNoBackups = errors.New("backups need Muxon Enterprise, and this server does not have them")

// VMBackupSummary is how a VM is backed up. Its names are those of the VM paths.
type VMBackupSummary struct {
	Status     string `json:"status"`
	PolicyID   string `json:"policy_id,omitempty"`
	PolicyName string `json:"policy_name,omitempty"`
}

// BackupSchedule says when a policy runs, in the time zone of each node.
type BackupSchedule struct {
	// Kind is HOURLY, DAILY or WEEKLY.
	Kind       string   `json:"kind"`
	EveryHours int      `json:"everyHours,omitempty"`
	Time       string   `json:"time,omitempty"`
	Days       []string `json:"days,omitempty"`
}

// BackupPolicy is a backup policy that a tenant can use.
type BackupPolicy struct {
	ID       string         `json:"id"`
	Name     string         `json:"name"`
	Enabled  bool           `json:"enabled"`
	Schedule BackupSchedule `json:"schedule"`
}

// BackupOptions is what a tenant can choose from.
type BackupOptions struct {
	Policies         []BackupPolicy `json:"policies"`
	DefaultPolicyID  string         `json:"defaultPolicyId,omitempty"`
	AllowNoPolicy    bool           `json:"allowNoPolicy"`
	MaxManualBackups int            `json:"maxManualBackups"`
}

// Backup is one backup of a VM.
type Backup struct {
	ID   string `json:"id"`
	VMID string `json:"vmId"`
	// Kind is SCHEDULED or MANUAL.
	Kind      string     `json:"kind"`
	Status    string     `json:"status"`
	MadeAt    time.Time  `json:"madeAt"`
	SizeBytes *int64     `json:"sizeBytes,omitempty"`
	Note      string     `json:"note,omitempty"`
	ExpiresAt *time.Time `json:"expiresAt,omitempty"`
}

// VMBackups is how a VM is backed up, and its backups.
type VMBackups struct {
	Status       string     `json:"status"`
	PolicyID     string     `json:"policyId,omitempty"`
	PolicyName   string     `json:"policyName,omitempty"`
	Reason       string     `json:"reason,omitempty"`
	LastBackupAt *time.Time `json:"lastBackupAt,omitempty"`
	NextBackupAt *time.Time `json:"nextBackupAt,omitempty"`
	Backups      []Backup   `json:"backups"`
}

// DeletedVM is a VM that is gone and can still be restored.
type DeletedVM struct {
	VMID             string     `json:"vmId"`
	Name             string     `json:"name"`
	DeletedAt        time.Time  `json:"deletedAt"`
	BackupsDeletedAt *time.Time `json:"backupsDeletedAt,omitempty"`
	Backups          []Backup   `json:"backups"`
}

// BackupCreate asks for a manual backup. The server keeps it for 30 days when KeepDays is 0.
type BackupCreate struct {
	Note     string `json:"note,omitempty"`
	KeepDays int    `json:"keepDays,omitempty"`
}

// RestoreNIC is a network card of a restored VM.
type RestoreNIC struct {
	SubnetID         string   `json:"subnetId"`
	SecurityGroupIDs []string `json:"securityGroupIds,omitempty"`
}

// RestoreAsNew asks for a new VM from a backup.
type RestoreAsNew struct {
	Name           string       `json:"name"`
	GrantID        string       `json:"tenantDatacenterGrantId"`
	StorageClass   string       `json:"storageClass,omitempty"`
	NICs           []RestoreNIC `json:"nics"`
	BackupPolicyID string       `json:"backupPolicyId,omitempty"`
	Start          bool         `json:"start"`
	ApprovalNote   string       `json:"approvalNote,omitempty"`
}

// RestoreOver replaces a VM with one of its backups.
type RestoreOver struct {
	BackupID string `json:"backupId"`
	// VMName has to be the name of the VM.
	VMName      string `json:"vmName"`
	BackUpFirst bool   `json:"backUpFirst"`
}

// enterpriseCall calls the API. A server without the capability refuses such a path in the same way as
// an object that does not exist, so it is asked what it can do.
func (c *Client) enterpriseCall(ctx context.Context, capability string, missing error, method, path string, body, out any) error {
	err := c.Do(ctx, method, path, nil, body, out)
	var refused *APIError
	if !errors.As(err, &refused) {
		return err
	}
	var info struct {
		Capabilities []string `json:"capabilities"`
	}
	if c.Do(ctx, get, "/info", nil, nil, &info) == nil && !slices.Contains(info.Capabilities, capability) {
		return missing
	}
	return err
}

func (c *Client) backupCall(ctx context.Context, method, path string, body, out any) error {
	return c.enterpriseCall(ctx, "data.backup", ErrNoBackups, method, path, body, out)
}

func tenantPath(tenantID string, more ...string) string {
	return seg(append([]string{"tenants", tenantID}, more...)...)
}

// BackupOptions returns the backup policies that a tenant can use.
func (c *Client) BackupOptions(ctx context.Context, tenantID string) (*BackupOptions, error) {
	var out BackupOptions
	return &out, c.backupCall(ctx, get, tenantPath(tenantID, "backup-policies"), nil, &out)
}

// VMBackups returns the backups of a VM, the newest first.
func (c *Client) VMBackups(ctx context.Context, tenantID, vmID string) (*VMBackups, error) {
	var out VMBackups
	return &out, c.backupCall(ctx, get, vmPath(tenantID, vmID, "backups"), nil, &out)
}

// SetVMBackupPolicy gives a VM another policy. An empty ID means none.
func (c *Client) SetVMBackupPolicy(ctx context.Context, tenantID, vmID, policyID string) error {
	var id *string
	if policyID = strings.TrimSpace(policyID); policyID != "" {
		id = &policyID
	}
	return c.backupCall(ctx, http.MethodPut, vmPath(tenantID, vmID, "backup-policy"), map[string]any{"policyId": id}, nil)
}

type started struct {
	VMID     string     `json:"vmId"`
	BackupID string     `json:"backupId"`
	JobID    string     `json:"jobId"`
	Approval *HeldError `json:"approval"`
}

// BackUpVM makes a backup now and returns its ID and the job that makes it.
func (c *Client) BackUpVM(ctx context.Context, tenantID, vmID string, req BackupCreate) (backupID, jobID string, err error) {
	var out started
	err = c.backupCall(ctx, post, vmPath(tenantID, vmID, "backups"), req, &out)
	return out.BackupID, out.JobID, err
}

// DeleteBackup removes a manual backup and returns the job that does it.
func (c *Client) DeleteBackup(ctx context.Context, tenantID, backupID string) (jobID string, err error) {
	var out started
	err = c.backupCall(ctx, http.MethodDelete, tenantPath(tenantID, "backups", backupID), nil, &out)
	return out.JobID, err
}

// ListDeletedVMs returns the deleted VMs that still have backups.
func (c *Client) ListDeletedVMs(ctx context.Context, tenantID string) ([]DeletedVM, error) {
	var out []DeletedVM
	return out, c.backupCall(ctx, get, tenantPath(tenantID, "deleted-vm-backups"), nil, &out)
}

// RestoreAsNew makes a new VM from a backup and returns its ID and job. The error is a *HeldError if
// the request waits for approval, and then there is no VM.
func (c *Client) RestoreAsNew(ctx context.Context, tenantID, backupID string, req RestoreAsNew) (vmID, jobID string, err error) {
	if req.NICs == nil {
		req.NICs = []RestoreNIC{}
	}
	var out started
	if err := c.backupCall(ctx, post, tenantPath(tenantID, "backups", backupID, "restore"), req, &out); err != nil {
		return "", "", err
	}
	if out.Approval != nil {
		return "", "", out.Approval
	}
	return out.VMID, out.JobID, nil
}

// RestoreOver replaces a stopped VM with one of its backups and returns the job.
func (c *Client) RestoreOver(ctx context.Context, tenantID, vmID string, req RestoreOver) (jobID string, err error) {
	var out started
	err = c.backupCall(ctx, post, vmPath(tenantID, vmID, "restore"), req, &out)
	return out.JobID, err
}
