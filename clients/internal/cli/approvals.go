package cli

import (
	"context"
	"errors"
	"fmt"
	"time"

	"github.com/spf13/cobra"

	"github.com/yorel-tech/muxon-core/clients/muxon"
)

func (a *app) approvalCmd() *cobra.Command {
	header := []string{"ID", "TENANT", "KIND", "FOR", "REQUESTER", "STATUS", "SENT"}
	row := func(r muxon.ApprovalRequest) []string {
		return []string{r.ID, r.TenantName, r.Kind, r.TargetName, r.Requester, r.Status, r.CreatedAt.Format(time.RFC3339)}
	}
	var allTenants bool
	// scoped runs in the tenant, or for all tenants, which have no tenant ID.
	scoped := func(fn func(ctx context.Context, s *session, cmd *cobra.Command, tenantID string, args []string) error) handler {
		return func(ctx context.Context, s *session, cmd *cobra.Command, args []string) error {
			if allTenants {
				return fn(ctx, s, cmd, "", args)
			}
			return inTenant(fn)(ctx, s, cmd, args)
		}
	}
	show := func(s *session, cmd *cobra.Command, r *muxon.ApprovalRequest) error {
		if err := s.print(cmd, r, header, [][]string{row(*r)}); err != nil {
			return err
		}
		if a.output == "json" {
			return nil
		}
		for _, vm := range r.VMs {
			size := func(v muxon.VMSize) string {
				return fmt.Sprintf("%d vCPUs, %d MB memory, %d MB storage", v.CPUs, v.MemoryMb, v.StorageMb)
			}
			text := size(vm.After)
			if vm.Before != nil {
				text = size(*vm.Before) + " to " + text
			}
			say(cmd, "VM %s: %s", vm.Name, text)
			if vm.Template != "" {
				say(cmd, "Template of %s: %s", vm.Name, vm.Template)
			}
		}
		if r.Lease != nil {
			say(cmd, "Expiry date: %s to %s", r.Lease.From.Format(time.RFC3339), r.Lease.To.Format(time.RFC3339))
		}
		if r.MonthlyCost != nil {
			say(cmd, "Per month: %.2f %s", *r.MonthlyCost, r.Currency)
		}
		for _, reason := range r.Reasons {
			say(cmd, "Needs approval: %s", reason)
		}
		if r.Note != "" {
			say(cmd, "Note: %s", r.Note)
		}
		if r.DecidedBy != "" {
			say(cmd, "Decided by: %s", r.DecidedBy)
		}
		if r.DecisionReason != "" {
			say(cmd, "Reason: %s", r.DecisionReason)
		}
		if r.Result != nil {
			for _, id := range r.Result.VMIDs {
				say(cmd, "VM ID: %s", id)
			}
			if r.Result.Error != "" {
				say(cmd, "Problem: %s", r.Result.Error)
			}
		}
		return nil
	}
	one := func(use, short string, do func(ctx context.Context, s *session, tenantID, id string) (*muxon.ApprovalRequest, error)) *cobra.Command {
		return a.run(use+" ID", short, cobra.ExactArgs(1),
			scoped(func(ctx context.Context, s *session, cmd *cobra.Command, tenantID string, args []string) error {
				r, err := do(ctx, s, tenantID, args[0])
				if err != nil {
					return err
				}
				return show(s, cmd, r)
			}))
	}

	var filter muxon.ApprovalFilter
	list := a.run("list", "List approval requests, the newest first", cobra.NoArgs,
		scoped(func(ctx context.Context, s *session, cmd *cobra.Command, tenantID string, _ []string) error {
			items, err := s.ListApprovals(ctx, tenantID, filter)
			if err != nil {
				return err
			}
			return table(s, cmd, items, header, row)
		}))
	list.Flags().StringVar(&filter.Status, "status", "", "only this status: waiting, approved, rejected, cancelled or expired")
	list.Flags().BoolVar(&filter.Mine, "mine", false, "only your own requests")

	var reason string
	reject := one("reject", "Reject a request", func(ctx context.Context, s *session, tenantID, id string) (*muxon.ApprovalRequest, error) {
		return s.Reject(ctx, tenantID, id, reason)
	})
	reject.Flags().StringVar(&reason, "reason", "", "why; the requester sees it")
	_ = reject.MarkFlagRequired("reason")

	c := group("approval", "Requests that wait for approval (Enterprise)",
		list,
		one("get", "Show a request", func(ctx context.Context, s *session, tenantID, id string) (*muxon.ApprovalRequest, error) {
			return s.GetApproval(ctx, tenantID, id)
		}),
		one("approve", "Approve a request, which carries it out", func(ctx context.Context, s *session, tenantID, id string) (*muxon.ApprovalRequest, error) {
			return s.Approve(ctx, tenantID, id)
		}),
		reject,
		one("cancel", "Take back your own request", func(ctx context.Context, s *session, tenantID, id string) (*muxon.ApprovalRequest, error) {
			if tenantID == "" {
				return nil, errors.New("cancel your request in its tenant, without --all-tenants")
			}
			return s.CancelApproval(ctx, tenantID, id)
		}))
	c.PersistentFlags().BoolVar(&allTenants, "all-tenants", false, "act for all tenants, as a platform administrator")
	return c
}
