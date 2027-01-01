package cli

import (
	"context"
	"errors"
	"fmt"
	"strconv"
	"strings"

	"github.com/spf13/cobra"

	"github.com/yorel-tech/muxon-core/clients/muxon"
)

// parseDevice reads TYPE or TYPE:COUNT.
func parseDevice(value string) (muxon.Device, error) {
	name, number, counted := strings.Cut(value, ":")
	count := int64(1)
	if counted {
		var err error
		if count, err = strconv.ParseInt(number, 10, 64); err != nil || count < 1 {
			return muxon.Device{}, fmt.Errorf("%q is not a device: give TYPE or TYPE:COUNT", value)
		}
	}
	if name == "" {
		return muxon.Device{}, fmt.Errorf("%q names no type of device", value)
	}
	return muxon.Device{Type: name, Count: count}, nil
}

func placementGroupID(ctx context.Context, s *session, tenantID, datacenterID, ref string) (string, error) {
	return resolve("placement group", ref,
		func() ([]muxon.PlacementGroup, error) { return s.ListPlacementGroups(ctx, tenantID, datacenterID) },
		func(g muxon.PlacementGroup) (string, string) { return g.ID, g.Name })
}

func (a *app) placementGroupCmd() *cobra.Command {
	header := []string{"ID", "NAME", "RULE", "STRENGTH", "STATE", "VMS"}
	row := func(g muxon.PlacementGroup) []string {
		names := []string{}
		for _, vm := range g.VMs {
			names = append(names, vm.Name)
		}
		return []string{g.ID, g.Name, strings.ToLower(g.Rule), strings.ToLower(g.Strength), g.State, strings.Join(names, ",")}
	}
	// ruleOf reads the flags. What is not given stays as it is in current.
	ruleOf := func(cmd *cobra.Command, current muxon.PlacementGroupInput) (muxon.PlacementGroupInput, error) {
		f := cmd.Flags()
		together, _ := f.GetBool("together")
		apart, _ := f.GetBool("apart")
		if together {
			current.Rule = "TOGETHER"
		}
		if apart {
			current.Rule = "APART"
		}
		if f.Changed("required") {
			current.Strength = "PREFERRED"
			if required, _ := f.GetBool("required"); required {
				current.Strength = "REQUIRED"
			}
		}
		if current.Rule == "" {
			return current, errors.New("say --apart or --together")
		}
		return current, nil
	}
	withRule := func(cmd *cobra.Command) *cobra.Command {
		cmd.Flags().Bool("apart", false, "keep the VMs on different servers")
		cmd.Flags().Bool("together", false, "keep the VMs on one server")
		cmd.Flags().Bool("required", false, "refuse a VM that cannot follow the rule; otherwise it is placed anyway")
		cmd.MarkFlagsMutuallyExclusive("apart", "together")
		return cmd
	}

	create := withRule(a.run("create NAME", "Create a placement group", cobra.ExactArgs(1),
		inDatacenter(func(ctx context.Context, s *session, cmd *cobra.Command, tenantID, dc string, args []string) error {
			in, err := ruleOf(cmd, muxon.PlacementGroupInput{Name: args[0]})
			if err != nil {
				return err
			}
			g, err := s.CreatePlacementGroup(ctx, tenantID, dc, in)
			if err != nil {
				return err
			}
			return s.print(cmd, g, header, [][]string{row(*g)})
		})))

	var name string
	update := withRule(a.run("update NAME|ID", "Change a placement group; its VMs stay where they are", cobra.ExactArgs(1),
		inDatacenter(func(ctx context.Context, s *session, cmd *cobra.Command, tenantID, dc string, args []string) error {
			id, err := placementGroupID(ctx, s, tenantID, dc, args[0])
			if err != nil {
				return err
			}
			g, err := s.GetPlacementGroup(ctx, tenantID, dc, id)
			if err != nil {
				return err
			}
			in, err := ruleOf(cmd, muxon.PlacementGroupInput{Name: g.Name, Rule: g.Rule, Strength: g.Strength})
			if err != nil {
				return err
			}
			if name != "" {
				in.Name = name
			}
			if g, err = s.UpdatePlacementGroup(ctx, tenantID, dc, id, in); err != nil {
				return err
			}
			return s.print(cmd, g, header, [][]string{row(*g)})
		})))
	update.Flags().StringVar(&name, "name", "", "new name")

	list := a.run("list", "List placement groups", cobra.NoArgs,
		inDatacenter(func(ctx context.Context, s *session, cmd *cobra.Command, tenantID, dc string, _ []string) error {
			items, err := s.ListPlacementGroups(ctx, tenantID, dc)
			if err != nil {
				return err
			}
			return table(s, cmd, items, header, row)
		}))
	remove := a.run("delete NAME|ID", "Delete a placement group without VMs", cobra.ExactArgs(1),
		inDatacenter(func(ctx context.Context, s *session, _ *cobra.Command, tenantID, dc string, args []string) error {
			id, err := placementGroupID(ctx, s, tenantID, dc, args[0])
			if err != nil {
				return err
			}
			return s.DeletePlacementGroup(ctx, tenantID, dc, id)
		}))

	join := a.run("add-vm GROUP VM", "Put a VM into a placement group; it stays on its server", cobra.ExactArgs(2),
		inDatacenter(func(ctx context.Context, s *session, _ *cobra.Command, tenantID, dc string, args []string) error {
			id, err := placementGroupID(ctx, s, tenantID, dc, args[0])
			if err != nil {
				return err
			}
			return setGroup(ctx, s, tenantID, args[1], id)
		}))
	leave := a.run("remove-vm VM", "Take a VM out of its placement group", cobra.ExactArgs(1),
		inDatacenter(func(ctx context.Context, s *session, _ *cobra.Command, tenantID, _ string, args []string) error {
			return setGroup(ctx, s, tenantID, args[0], "")
		}))

	return needsDatacenter(group("placement-group", "Groups of VMs that stay on different servers, or on one; the datacenter needs at least three servers",
		list, create, update, remove, join, leave))
}

func setGroup(ctx context.Context, s *session, tenantID, vmRef, groupID string) error {
	id, err := vmID(ctx, s, tenantID, vmRef)
	if err != nil {
		return err
	}
	vm, err := s.GetVM(ctx, tenantID, id)
	if err != nil {
		return err
	}
	return s.SetVMPlacementGroup(ctx, tenantID, vm, groupID)
}
