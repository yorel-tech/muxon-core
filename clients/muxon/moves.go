package muxon

import (
	"context"
	"fmt"
	"net/http"
	"net/url"
	"strconv"
	"time"
)

// MoveTarget is a server that a VM could move to.
type MoveTarget struct {
	Node Named `json:"node"`
	// Reasons say why it cannot move there. Empty means that it can.
	Reasons []string `json:"reasons"`
	// BrokenPreferences are the wishes of its placement group that would not be met there.
	BrokenPreferences []string `json:"brokenPreferences"`
}

// MoveTargets says whether a VM can move, and where to.
type MoveTargets struct {
	// State is NOW, WHEN_STOPPED or NEVER.
	State             string       `json:"state"`
	Reasons           []string     `json:"reasons"`
	LocalDiskBytes    int64        `json:"localDiskBytes"`
	CurrentNode       *Named       `json:"currentNode,omitempty"`
	RecommendedNodeID string       `json:"recommendedNodeId,omitempty"`
	Targets           []MoveTarget `json:"targets"`
}

// VMMoveRequest asks for a move. Muxon chooses the server when TargetNodeID is empty.
type VMMoveRequest struct {
	VMID         string `json:"vmId"`
	TargetNodeID string `json:"targetNodeId,omitempty"`
	// When is NOW or WHEN_STOPPED. Empty means NOW.
	When string `json:"when,omitempty"`
}

// VMMove is one move of a VM to another server.
type VMMove struct {
	ID       string `json:"id"`
	VMID     string `json:"vmId"`
	VMName   string `json:"vmName,omitempty"`
	TenantID string `json:"tenantId,omitempty"`
	FromNode *Named `json:"fromNode,omitempty"`
	ToNode   *Named `json:"toNode,omitempty"`
	// State is WAITING, RUNNING, DONE, FAILED or CANCELLED.
	State              string `json:"state"`
	WhenStopped        bool   `json:"whenStopped"`
	CancelRequested    bool   `json:"cancelRequested"`
	LocalDiskBytes     int64  `json:"localDiskBytes,omitempty"`
	ProgressPercentage *int   `json:"progressPercentage,omitempty"`
	CurrentStep        string `json:"currentStep,omitempty"`
	Error              string `json:"error,omitempty"`
	// Cause is ADMIN for a move that somebody asked Muxon for, and OUTSIDE for one made at the hypervisor.
	Cause string `json:"cause,omitempty"`
	// RequestedBy is who asked for the move, or the user of the hypervisor who made it.
	RequestedBy string     `json:"requestedBy,omitempty"`
	CreatedAt   *time.Time `json:"createdAt,omitempty"`
}

// BrokenRule is a placement group, a placement policy or a CPU type that a VM breaks.
type BrokenRule struct {
	// Kind is GROUP, POLICY or CPU_TYPE.
	Kind     string `json:"kind"`
	ID       string `json:"id,omitempty"`
	Name     string `json:"name"`
	Required bool   `json:"required"`
}

// ComplianceFix says what a fix would do now.
type ComplianceFix struct {
	// State is NOW, WHEN_STOPPED or NEVER.
	State          string   `json:"state"`
	Reasons        []string `json:"reasons"`
	TargetNode     *Named   `json:"targetNode,omitempty"`
	LocalDiskBytes int64    `json:"localDiskBytes,omitempty"`
}

// NoncompliantVM is a VM that is not where the placement rules want it.
type NoncompliantVM struct {
	VMID       string `json:"vmId"`
	VMName     string `json:"vmName"`
	TenantID   string `json:"tenantId"`
	TenantName string `json:"tenantName"`
	Node       *Named `json:"node"`
	// State is NOT_COMPLIANT, or PREFERENCE_NOT_MET when the rules only hold when possible.
	State string       `json:"state"`
	Rules []BrokenRule `json:"rules"`
	Since *time.Time   `json:"since,omitempty"`
	// Cause is MOVED_OUTSIDE, POLICY_CHANGED, GROUP_CHANGED or UNKNOWN.
	Cause       string         `json:"cause"`
	OutsideMove *VMMove        `json:"outsideMove,omitempty"`
	OpenMove    *VMMove        `json:"openMove,omitempty"`
	Fix         *ComplianceFix `json:"fix,omitempty"`
}

// FixResult is the move that fixes a VM, or why there is none.
type FixResult struct {
	VMID  string  `json:"vmId"`
	Move  *VMMove `json:"move,omitempty"`
	Error string  `json:"error,omitempty"`
}

// NoncompliantVMs is what breaks a placement rule in a datacenter.
type NoncompliantVMs struct {
	Items []NoncompliantVM `json:"items"`
	// FixError says why the fixes could not be checked.
	FixError string `json:"fixError,omitempty"`
}

// ListNoncompliantVMs returns the VMs that break a placement rule. With withFix it also asks the hypervisor what a
// fix would do.
func (c *Client) ListNoncompliantVMs(ctx context.Context, datacenterID string, withFix bool) (*NoncompliantVMs, error) {
	var out NoncompliantVMs
	query := url.Values{"withFix": {strconv.FormatBool(withFix)}}
	return &out, c.Do(ctx, get, seg("datacenters", datacenterID, "noncompliant-vms"), query, nil, &out)
}

// FixNoncompliantVMs starts a move for each of these VMs, at most 20 at once.
func (c *Client) FixNoncompliantVMs(ctx context.Context, datacenterID string, vmIDs []string) ([]FixResult, error) {
	var out struct {
		Items []FixResult `json:"items"`
	}
	return out.Items, c.Do(ctx, post, seg("datacenters", datacenterID, "noncompliant-vms", "fix"), nil,
		map[string]any{"vmIds": vmIDs}, &out)
}

func movesPath(datacenterID string, more ...string) string {
	return seg(append([]string{"datacenters", datacenterID, "vm-moves"}, more...)...)
}

// ListMoveTargets asks the hypervisor where a VM can move to.
func (c *Client) ListMoveTargets(ctx context.Context, datacenterID, vmID string) (*MoveTargets, error) {
	var out MoveTargets
	return &out, c.Do(ctx, get, seg("datacenters", datacenterID, "vms", vmID, "move-targets"), nil, nil, &out)
}

// MoveVM asks for a move. The error says why, if the VM cannot move.
func (c *Client) MoveVM(ctx context.Context, datacenterID string, req VMMoveRequest) (*VMMove, error) {
	var out VMMove
	return &out, c.Do(ctx, post, movesPath(datacenterID), nil, req, &out)
}

// ListMoves returns the running and waiting moves of a datacenter, and the ones that ended lately.
func (c *Client) ListMoves(ctx context.Context, datacenterID string) ([]VMMove, error) {
	var out struct {
		Items []VMMove `json:"items"`
	}
	return out.Items, c.Do(ctx, get, movesPath(datacenterID), nil, nil, &out)
}

// CancelMove takes back a waiting move, or stops a running one. The VM stays on its server.
func (c *Client) CancelMove(ctx context.Context, datacenterID, id string) (*VMMove, error) {
	var out VMMove
	return &out, c.Do(ctx, post, movesPath(datacenterID, id, "cancel"), nil, nil, &out)
}

// WaitForMove returns when a running move has ended. A move that did not succeed is an error.
func (c *Client) WaitForMove(ctx context.Context, datacenterID, id string) (*VMMove, error) {
	var move *VMMove
	err := c.poll(ctx, func() (bool, error) {
		moves, err := c.ListMoves(ctx, datacenterID)
		if err != nil {
			return false, err
		}
		for i := range moves {
			if moves[i].ID == id {
				move = &moves[i]
				switch move.State {
				case "DONE":
					return true, nil
				case "FAILED", "CANCELLED":
					return false, fmt.Errorf("the move %s: %s", map[string]string{"FAILED": "failed", "CANCELLED": "was cancelled"}[move.State], move.Error)
				}
				return false, nil
			}
		}
		return false, fmt.Errorf("the move %s is gone", id)
	})
	return move, err
}

// SetVMMoveWhileRunning says whether Muxon may move the VM while it runs.
func (c *Client) SetVMMoveWhileRunning(ctx context.Context, tenantID, id string, allowed bool) error {
	return c.Do(ctx, http.MethodPatch, vmPath(tenantID, id), nil, map[string]any{"moveWhileRunning": allowed}, nil)
}
