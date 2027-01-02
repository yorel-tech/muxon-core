package cli

import (
	"context"
	"errors"
	"fmt"
	"strings"

	"github.com/spf13/cobra"

	"github.com/yorel-tech/muxon-core/clients/muxon"
)

const moveWhileRunningHelp = "let Muxon move the VM to another server while it runs, which can pause it for a moment; " +
	"with =false it only moves while it is stopped"

// onVM runs fn with a VM and the ID of its datacenter.
func onVM(fn func(ctx context.Context, s *session, cmd *cobra.Command, vm *muxon.VM, dc string) error) handler {
	return inTenant(func(ctx context.Context, s *session, cmd *cobra.Command, tenantID string, args []string) error {
		id, err := vmID(ctx, s, tenantID, args[0])
		if err != nil {
			return err
		}
		vm, err := s.GetVM(ctx, tenantID, id)
		if err != nil {
			return err
		}
		dc, err := s.DatacenterOfVM(ctx, tenantID, vm)
		if err != nil {
			return err
		}
		return fn(ctx, s, cmd, vm, dc)
	})
}

func nodeName(n *muxon.Named) string {
	if n == nil {
		return "-"
	}
	return first(n.Name, n.ID)
}

func movedBy(m muxon.VMMove) string {
	if m.Cause == "OUTSIDE" {
		return strings.TrimSpace("outside Muxon " + m.RequestedBy)
	}
	return first(m.RequestedBy, "-")
}

func noncompliantRow(v muxon.NoncompliantVM) []string {
	rules := []string{}
	for _, r := range v.Rules {
		rules = append(rules, strings.ToLower(strings.ReplaceAll(r.Kind, "_", " "))+" "+r.Name)
	}
	cause := strings.ToLower(strings.ReplaceAll(v.Cause, "_", " "))
	if v.OutsideMove != nil && v.OutsideMove.RequestedBy != "" {
		cause += " by " + v.OutsideMove.RequestedBy
	}
	fix := "not checked"
	switch {
	case v.OpenMove != nil:
		fix = "moving to " + nodeName(v.OpenMove.ToNode)
		if v.OpenMove.State == "WAITING" {
			fix = "moves when it is next stopped"
		}
	case v.Fix != nil && v.Fix.State == "NEVER":
		fix = "no: " + strings.Join(v.Fix.Reasons, " ")
	case v.Fix != nil:
		fix = "to " + nodeName(v.Fix.TargetNode)
		if v.Fix.State == "WHEN_STOPPED" {
			fix += " when it is stopped"
		}
	}
	return []string{v.VMID, v.VMName, v.TenantName, nodeName(v.Node), v.State, strings.Join(rules, ", "), cause, fix}
}

// maxFixes is how many VMs to fix in one request. Muxon allows 20, but asks the hypervisor about each.
const maxFixes = 10

// fixVMs fixes the named VMs, or all when there are no names.
func fixVMs(ctx context.Context, s *session, cmd *cobra.Command, dc string, names []string, wait bool, header []string, row func(muxon.VMMove) []string) error {
	found, err := s.ListNoncompliantVMs(ctx, dc, false)
	if err != nil {
		return err
	}
	broken := found.Items
	vmNames := map[string]string{}
	ids := []string{}
	for _, v := range broken {
		vmNames[v.VMID] = v.VMName
		if len(names) == 0 && v.OpenMove == nil {
			ids = append(ids, v.VMID)
		}
	}
	for _, name := range names {
		id, err := resolve("VM that breaks a rule", name, func() ([]muxon.NoncompliantVM, error) { return broken, nil },
			func(v muxon.NoncompliantVM) (string, string) { return v.VMID, v.VMName })
		if err != nil {
			return err
		}
		ids = append(ids, id)
	}
	var moves []muxon.VMMove
	var failed []error
	for start := 0; start < len(ids); start += maxFixes {
		results, err := s.FixNoncompliantVMs(ctx, dc, ids[start:min(start+maxFixes, len(ids))])
		if err != nil {
			failed = append(failed, err)
			break
		}
		for _, r := range results {
			if r.Move == nil {
				failed = append(failed, fmt.Errorf("%s: %s", first(vmNames[r.VMID], r.VMID), r.Error))
				continue
			}
			moves = append(moves, *r.Move)
		}
	}
	for i, m := range moves {
		if m.State == "WAITING" {
			say(cmd, "%s moves when it is next stopped.", first(m.VMName, m.VMID))
			continue
		}
		if wait {
			ended, err := s.WaitForMove(ctx, dc, m.ID)
			if err != nil {
				failed = append(failed, fmt.Errorf("%s: %w", first(m.VMName, m.VMID), err))
				continue
			}
			moves[i] = *ended
		}
	}
	if err := table(s, cmd, moves, header, row); err != nil {
		return err
	}
	return errors.Join(failed...)
}

// vmMoveCmds are the commands of 'muxon vm' that move VMs, and the one that says whether they may be moved.
func (a *app) vmMoveCmds(wait *bool) []*cobra.Command {
	header := []string{"ID", "VM", "FROM", "TO", "STATE", "PROGRESS", "BY", "ERROR"}
	row := func(m muxon.VMMove) []string {
		progress := "-"
		if m.ProgressPercentage != nil {
			progress = fmt.Sprintf("%d%%", *m.ProgressPercentage)
		}
		return []string{m.ID, first(m.VMName, m.VMID), nodeName(m.FromNode), nodeName(m.ToNode), m.State, progress, movedBy(m), m.Error}
	}

	targets := a.run("move-targets NAME|ID", "Show the servers that a VM can move to (platform administrators)", cobra.ExactArgs(1),
		onVM(func(ctx context.Context, s *session, cmd *cobra.Command, vm *muxon.VM, dc string) error {
			found, err := s.ListMoveTargets(ctx, dc, vm.ID)
			if err != nil {
				return err
			}
			switch found.State {
			case "NEVER":
				say(cmd, "The VM cannot move: %s", strings.Join(found.Reasons, " "))
			case "WHEN_STOPPED":
				say(cmd, "The VM can move when it is stopped: %s", strings.Join(found.Reasons, " "))
			}
			rows := [][]string{}
			for _, t := range found.Targets {
				verdict := "yes"
				if t.Node.ID == found.RecommendedNodeID {
					verdict = "recommended"
				}
				if len(t.Reasons) > 0 {
					verdict = "no"
				}
				rows = append(rows, []string{t.Node.ID, t.Node.Name, verdict, strings.Join(append(t.Reasons, t.BrokenPreferences...), " ")})
			}
			return s.print(cmd, found, []string{"ID", "SERVER", "FITS", "REASON"}, rows)
		}))

	var to string
	var whenStopped bool
	move := a.run("move NAME|ID", "Move a VM to another server (platform administrators)", cobra.ExactArgs(1),
		onVM(func(ctx context.Context, s *session, cmd *cobra.Command, vm *muxon.VM, dc string) error {
			req := muxon.VMMoveRequest{VMID: vm.ID}
			if whenStopped {
				req.When = "WHEN_STOPPED"
			}
			if to != "" {
				var err error
				if req.TargetNodeID, err = resolve("server", to, func() ([]muxon.MoveTarget, error) {
					found, err := s.ListMoveTargets(ctx, dc, vm.ID)
					if err != nil {
						return nil, err
					}
					if found.CurrentNode != nil && found.CurrentNode.Name == to {
						return nil, errors.New("the VM is there already")
					}
					return found.Targets, nil
				}, func(t muxon.MoveTarget) (string, string) { return t.Node.ID, t.Node.Name }); err != nil {
					return err
				}
			}
			m, err := s.MoveVM(ctx, dc, req)
			if err != nil {
				return err
			}
			switch {
			case m.State == "WAITING":
				say(cmd, "The VM moves when it is next stopped.")
			case *wait:
				if m, err = s.WaitForMove(ctx, dc, m.ID); err != nil {
					return err
				}
			}
			return s.print(cmd, m, header, [][]string{row(*m)})
		}))
	move.Flags().StringVar(&to, "to", "", "name or ID of the server; Muxon chooses one when left out")
	move.Flags().BoolVar(&whenStopped, "when-stopped", false, "wait until the VM is stopped for another reason")

	cancel := a.run("cancel-move NAME|ID", "Cancel the move of a VM, which stays on its server (platform administrators)", cobra.ExactArgs(1),
		onVM(func(ctx context.Context, s *session, cmd *cobra.Command, vm *muxon.VM, dc string) error {
			all, err := s.ListMoves(ctx, dc)
			if err != nil {
				return err
			}
			for _, m := range all {
				if m.VMID == vm.ID && (m.State == "WAITING" || m.State == "RUNNING") {
					ended, err := s.CancelMove(ctx, dc, m.ID)
					if err != nil {
						return err
					}
					return s.print(cmd, ended, header, [][]string{row(*ended)})
				}
			}
			return fmt.Errorf("the VM %s has no move to cancel", vm.Name)
		}))

	moves := needsDatacenter(a.run("moves", "List the moves of a datacenter (platform administrators)", cobra.NoArgs,
		inDatacenter(func(ctx context.Context, s *session, cmd *cobra.Command, _, dc string, _ []string) error {
			items, err := s.ListMoves(ctx, dc)
			if err != nil {
				return err
			}
			return table(s, cmd, items, header, row)
		})))

	noncompliant := needsDatacenter(a.run("noncompliant", "List the VMs that break a placement rule (platform administrators)", cobra.NoArgs,
		inDatacenter(func(ctx context.Context, s *session, cmd *cobra.Command, _, dc string, _ []string) error {
			found, err := s.ListNoncompliantVMs(ctx, dc, true)
			if err != nil {
				return err
			}
			if found.FixError != "" {
				say(cmd, "The fixes could not be checked: %s", found.FixError)
			}
			return table(s, cmd, found.Items, []string{"ID", "VM", "TENANT", "SERVER", "STATE", "RULES", "CAUSE", "FIX"}, noncompliantRow)
		})))

	var all bool
	fix := needsDatacenter(a.run("fix [NAME|ID]...", "Move VMs that break a placement rule to where it wants them (platform administrators)", cobra.ArbitraryArgs,
		inDatacenter(func(ctx context.Context, s *session, cmd *cobra.Command, _, dc string, args []string) error {
			if all == (len(args) > 0) {
				return errors.New("name the VMs, or use --all")
			}
			return fixVMs(ctx, s, cmd, dc, args, *wait, header, row)
		})))
	fix.Flags().BoolVar(&all, "all", false, "every VM that 'muxon vm noncompliant' lists")

	var description string
	var allowed bool
	update := a.run("update NAME|ID", "Change the description of a VM, or whether it may move while it runs", cobra.ExactArgs(1),
		inTenant(func(ctx context.Context, s *session, cmd *cobra.Command, tenantID string, args []string) error {
			id, err := vmID(ctx, s, tenantID, args[0])
			if err != nil {
				return err
			}
			if cmd.Flags().Changed("description") {
				if err := s.SetVMDescription(ctx, tenantID, id, description); err != nil {
					return err
				}
			}
			if cmd.Flags().Changed("move-while-running") {
				return s.SetVMMoveWhileRunning(ctx, tenantID, id, allowed)
			}
			return nil
		}))
	update.Flags().StringVar(&description, "description", "", "new description")
	update.Flags().BoolVar(&allowed, "move-while-running", true, moveWhileRunningHelp)
	update.MarkFlagsOneRequired("description", "move-while-running")

	return []*cobra.Command{update, targets, move, moves, cancel, noncompliant, fix}
}
