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

// vmMoveCmds are the commands of 'muxon vm' that move VMs, and the one that says whether they may be moved.
func (a *app) vmMoveCmds(wait *bool) []*cobra.Command {
	header := []string{"ID", "VM", "FROM", "TO", "STATE", "PROGRESS", "ERROR"}
	row := func(m muxon.VMMove) []string {
		progress := "-"
		if m.ProgressPercentage != nil {
			progress = fmt.Sprintf("%d%%", *m.ProgressPercentage)
		}
		return []string{m.ID, first(m.VMName, m.VMID), nodeName(m.FromNode), nodeName(m.ToNode), m.State, progress, m.Error}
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

	return []*cobra.Command{update, targets, move, moves, cancel}
}
