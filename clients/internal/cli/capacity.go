package cli

import (
	"context"
	"errors"
	"fmt"
	"math"
	"strconv"

	"github.com/spf13/cobra"

	"github.com/yorel-tech/muxon-core/clients/muxon"
)

// anyDatacenter finds a datacenter by its name, for commands that are not about a tenant.
func anyDatacenter(ctx context.Context, s *session, ref string) (string, error) {
	return resolve("datacenter", ref, func() ([]muxon.Datacenter, error) { return s.ListDatacenters(ctx) },
		func(d muxon.Datacenter) (string, string) { return d.ID, d.Name })
}

// amount shows a number with at most two decimals, and nothing known as "-".
func amount(v *float64, unit float64) string {
	if v == nil {
		return "-"
	}
	return strconv.FormatFloat(math.Round(*v/unit*100)/100, 'f', -1, 64)
}

func (a *app) capacityCmds() []*cobra.Command {
	show := a.run("capacity NAME|ID", "Show how much of a datacenter is given out", cobra.ExactArgs(1),
		func(ctx context.Context, s *session, cmd *cobra.Command, args []string) error {
			id, err := anyDatacenter(ctx, s, args[0])
			if err != nil {
				return err
			}
			c, err := s.GetCapacitySummary(ctx, id)
			if err != nil {
				return err
			}
			row := func(name string, v muxon.CapacityAmounts, unit float64) []string {
				limits := amount(&v.Limits, unit)
				if v.TenantsWithoutLimit > 0 {
					limits += fmt.Sprintf(" (%d tenants without)", v.TenantsWithoutLimit)
				}
				return []string{name, amount(&v.Installed, unit), amount(&v.Usable, unit), amount(&v.Given, unit), limits,
					amount(v.Ratio, 1), amount(v.Guaranteed, unit), amount(v.Guaranteeable, unit)}
			}
			return s.print(cmd, c,
				[]string{"RESOURCE", "IN SERVERS", "FOR VMS", "GIVEN TO VMS", "LIMITS", "RATIO", "GUARANTEED", "CAN BE GUARANTEED"},
				[][]string{row("memory GB", c.Memory, 1024), row("CPUs", c.CPU, 1)})
		})

	var allowed bool
	var hostMemory int64
	set := a.run("set-capacity NAME|ID", "Allow memory overcommit or not, and set what each server keeps for itself", cobra.ExactArgs(1),
		func(ctx context.Context, s *session, cmd *cobra.Command, args []string) error {
			var in muxon.CapacitySettings
			if cmd.Flags().Changed("memory-overcommit") {
				in.MemoryOvercommitAllowed = &allowed
			}
			if cmd.Flags().Changed("host-memory-mb") {
				in.HostMemoryMb = &hostMemory
			}
			if in == (muxon.CapacitySettings{}) {
				return errors.New("say --memory-overcommit or --host-memory-mb")
			}
			id, err := anyDatacenter(ctx, s, args[0])
			if err != nil {
				return err
			}
			return s.SetCapacitySettings(ctx, id, in)
		})
	set.Flags().BoolVar(&allowed, "memory-overcommit", false, "VMs of a server may have more memory together than it has")
	set.Flags().Int64Var(&hostMemory, "host-memory-mb", 0, "memory in MB that each server keeps for itself; 0 is the default")

	var cpu, memory int64
	guarantee := a.run("guarantee NAME|ID", "Guarantee a part of its limits to a tenant (Enterprise)", cobra.ExactArgs(1),
		inTenant(func(ctx context.Context, s *session, cmd *cobra.Command, tenantID string, args []string) error {
			changesCPU, changesMemory := cmd.Flags().Changed("cpu-percent"), cmd.Flags().Changed("memory-percent")
			if !changesCPU && !changesMemory {
				return errors.New("say --cpu-percent or --memory-percent")
			}
			dc, err := s.datacenter(ctx, tenantID, args[0])
			if err != nil {
				return err
			}
			grant, err := s.GetGrant(ctx, tenantID, dc)
			if err != nil {
				return err
			}
			now := grant.Guarantee
			if now == nil {
				now = &muxon.GrantGuarantee{}
			}
			if !changesCPU {
				cpu = now.CPUPercent
			}
			if !changesMemory {
				memory = now.MemoryPercent
			}
			g, err := s.SetGrantGuarantee(ctx, tenantID, dc, cpu, memory)
			if err != nil {
				return err
			}
			mb, used := float64(g.MemoryMb), float64(g.UsedMemoryMb)
			return s.print(cmd, g, []string{"RESOURCE", "PERCENT", "GUARANTEED", "USED BY VMS"}, [][]string{
				{"memory GB", strconv.FormatInt(g.MemoryPercent, 10), amount(&mb, 1024), amount(&used, 1024)},
				{"CPUs", strconv.FormatInt(g.CPUPercent, 10), amount(&g.CPUs, 1), amount(&g.UsedCPUs, 1)},
			})
		}))
	guarantee.Flags().Int64Var(&cpu, "cpu-percent", 0, "part of the CPU limit, 0 to 100")
	guarantee.Flags().Int64Var(&memory, "memory-percent", 0, "part of the memory limit, 0 to 100")
	return []*cobra.Command{show, set, guarantee}
}

// share is what a user types instead of a number to give a VM the share of its tenant.
const share = "share"

func parseCPUs(text string) (*float64, error) {
	if text == share {
		return nil, nil
	}
	v, err := strconv.ParseFloat(text, 64)
	if err != nil || !(v >= 0) || math.IsInf(v, 0) {
		return nil, fmt.Errorf("%q is not a number of CPUs, nor %q", text, share)
	}
	return &v, nil
}

func parseMemoryMb(text string) (*int64, error) {
	if text == share {
		return nil, nil
	}
	v, err := strconv.ParseInt(text, 10, 64)
	if err != nil || v < 0 {
		return nil, fmt.Errorf("%q is not an amount of memory in MB, nor %q", text, share)
	}
	return &v, nil
}

func (a *app) vmGuaranteeCmd() *cobra.Command {
	var cpus, memory string
	c := a.run("guarantee NAME|ID", "Guarantee an amount to a VM, without a restart (Enterprise)", cobra.ExactArgs(1),
		inTenant(func(ctx context.Context, s *session, cmd *cobra.Command, tenantID string, args []string) error {
			if cpus == "" && memory == "" {
				return errors.New("say --cpus or --memory-mb")
			}
			id, err := vmID(ctx, s, tenantID, args[0])
			if err != nil {
				return err
			}
			v, err := s.GetVM(ctx, tenantID, id)
			if err != nil {
				return err
			}
			// What is not given stays as it is.
			ownCPUs, ownMemory := v.OwnGuarantee()
			if cpus != "" {
				if ownCPUs, err = parseCPUs(cpus); err != nil {
					return err
				}
			}
			if memory != "" {
				if ownMemory, err = parseMemoryMb(memory); err != nil {
					return err
				}
			}
			g, err := s.SetVMGuarantee(ctx, tenantID, id, ownCPUs, ownMemory)
			if err != nil {
				return err
			}
			from := func(own bool) string {
				if own {
					return "VM"
				}
				return "tenant"
			}
			mb := float64(g.MemoryMb)
			return s.print(cmd, g, []string{"RESOURCE", "GUARANTEED", "SET FOR"}, [][]string{
				{"memory GB", amount(&mb, 1024), from(g.OwnMemory)},
				{"CPUs", amount(&g.CPUs, 1), from(g.OwnCPUs)},
			})
		}))
	c.Flags().StringVar(&cpus, "cpus", "", `CPUs that the VM always gets, or "share" for the share of the tenant`)
	c.Flags().StringVar(&memory, "memory-mb", "", `memory in MB that the VM always gets, or "share" for the share of the tenant`)
	return c
}
