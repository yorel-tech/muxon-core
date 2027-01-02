package muxon

import (
	"context"
	"fmt"
	"net/url"
	"strings"
	"time"
)

// HeldError means that the server did not carry a request out, because an approval rule holds it
// until someone approves it (Enterprise).
type HeldError struct {
	RequestID string    `json:"id"`
	Approver  string    `json:"approver"`
	Reasons   []string  `json:"reasons"`
	ExpiresAt time.Time `json:"expiresAt"`
}

func (e *HeldError) Error() string {
	who := "an approver of the tenant"
	if e.Approver == "PLATFORM" {
		who = "a platform administrator"
	}
	return fmt.Sprintf("nothing was done yet: approval request %s waits until %s for %s (%s)",
		e.RequestID, e.ExpiresAt.Format(time.RFC3339), who, strings.Join(e.Reasons, "; "))
}

// VMSize is the size of a VM in an approval request.
type VMSize struct {
	CPUs      int64 `json:"cpus"`
	MemoryMb  int64 `json:"memoryMb"`
	StorageMb int64 `json:"storageMb"`
}

// ApprovalRequest is a request that needs approval, or needed it.
type ApprovalRequest struct {
	ID         string `json:"id"`
	TenantID   string `json:"tenantId"`
	TenantName string `json:"tenantName"`
	Datacenter string `json:"datacenterName,omitempty"`
	Kind       string `json:"kind"`
	Status     string `json:"status"`
	Approver   string `json:"approver"`
	Requester  string `json:"requester"`
	TargetID   string `json:"targetId,omitempty"`
	TargetName string `json:"targetName"`
	VMs        []struct {
		Name     string  `json:"name"`
		Before   *VMSize `json:"before,omitempty"`
		After    VMSize  `json:"after"`
		Template string  `json:"template,omitempty"`
	} `json:"vms"`
	Lease *struct {
		From     time.Time `json:"from"`
		To       time.Time `json:"to"`
		Renewals int       `json:"renewals"`
	} `json:"lease,omitempty"`
	MonthlyCost    *float64        `json:"monthlyCost,omitempty"`
	Currency       string          `json:"currency,omitempty"`
	Reasons        []string        `json:"reasons"`
	Note           string          `json:"note,omitempty"`
	CreatedAt      time.Time       `json:"createdAt"`
	ExpiresAt      time.Time       `json:"expiresAt"`
	DecidedAt      *time.Time      `json:"decidedAt,omitempty"`
	DecidedBy      string          `json:"decidedBy,omitempty"`
	DecisionReason string          `json:"decisionReason,omitempty"`
	Result         *ApprovalResult `json:"result,omitempty"`
}

// ApprovalResult is what came of an approved request.
type ApprovalResult struct {
	VMIDs   []string `json:"vmIds"`
	StackID string   `json:"stackId,omitempty"`
	JobIDs  []string `json:"jobIds"`
	Error   string   `json:"error,omitempty"`
}

// ApprovalFilter picks approval requests.
type ApprovalFilter struct {
	// Status is WAITING, APPROVED, REJECTED, CANCELLED or EXPIRED. Empty means all.
	Status string
	// Mine picks the caller's own requests. It has no meaning for all tenants.
	Mine bool
}

// An empty tenant ID stands for all tenants, which only a platform approver can use.
func approvalPath(tenantID string, more ...string) string {
	if tenantID == "" {
		return seg(append([]string{"approval-requests"}, more...)...)
	}
	return seg(append([]string{"tenants", tenantID, "approval-requests"}, more...)...)
}

// ListApprovals returns the requests of a tenant, or of all tenants if tenantID is empty, the newest first.
func (c *Client) ListApprovals(ctx context.Context, tenantID string, filter ApprovalFilter) ([]ApprovalRequest, error) {
	q := url.Values{"size": {"200"}}
	if filter.Status != "" {
		q.Set("status", strings.ToUpper(filter.Status))
	}
	if filter.Mine {
		q.Set("mine", "true")
	}
	var all []ApprovalRequest
	// These pages start at 0, unlike those of the other lists.
	for page := 0; ; page++ {
		q.Set("page", fmt.Sprint(page))
		var out struct {
			Items []ApprovalRequest `json:"items"`
			Total int               `json:"total"`
		}
		if err := c.Do(ctx, get, approvalPath(tenantID), q, nil, &out); err != nil {
			return nil, err
		}
		all = append(all, out.Items...)
		if len(out.Items) == 0 || len(all) >= out.Total {
			return all, nil
		}
	}
}

func (c *Client) GetApproval(ctx context.Context, tenantID, id string) (*ApprovalRequest, error) {
	var out ApprovalRequest
	return &out, c.Do(ctx, get, approvalPath(tenantID, id), nil, nil, &out)
}

func (c *Client) decide(ctx context.Context, tenantID, id, action string, body any) (*ApprovalRequest, error) {
	var out ApprovalRequest
	return &out, c.Do(ctx, post, approvalPath(tenantID, id, action), nil, body, &out)
}

// Approve carries a request out.
func (c *Client) Approve(ctx context.Context, tenantID, id string) (*ApprovalRequest, error) {
	return c.decide(ctx, tenantID, id, "approve", nil)
}

// Reject ends a request. The requester sees the reason.
func (c *Client) Reject(ctx context.Context, tenantID, id, reason string) (*ApprovalRequest, error) {
	return c.decide(ctx, tenantID, id, "reject", map[string]string{"reason": reason})
}

// CancelApproval takes the caller's own request back.
func (c *Client) CancelApproval(ctx context.Context, tenantID, id string) (*ApprovalRequest, error) {
	return c.decide(ctx, tenantID, id, "cancel", nil)
}
