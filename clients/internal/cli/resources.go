package cli

import (
	"context"
	"encoding/json"
	"fmt"
	"net/url"
	"strconv"
	"strings"

	"github.com/spf13/cobra"

	"github.com/yorel-tech/muxon-core/clients/muxon"
)

type handler = func(ctx context.Context, s *session, cmd *cobra.Command, args []string) error

// inTenant resolves the tenant before the command runs.
func inTenant(fn func(ctx context.Context, s *session, cmd *cobra.Command, tenantID string, args []string) error) handler {
	return func(ctx context.Context, s *session, cmd *cobra.Command, args []string) error {
		tenantID, err := s.tenant(ctx)
		if err != nil {
			return err
		}
		return fn(ctx, s, cmd, tenantID, args)
	}
}

func say(cmd *cobra.Command, format string, args ...any) {
	fmt.Fprintf(cmd.ErrOrStderr(), format+"\n", args...)
}

func (a *app) tenantCmd() *cobra.Command {
	header := []string{"ID", "NAME", "STATUS"}
	row := func(t muxon.Tenant) []string { return []string{t.ID, t.Name, t.Status} }
	var displayName string
	create := a.run("create NAME", "Create a tenant", cobra.ExactArgs(1),
		func(ctx context.Context, s *session, cmd *cobra.Command, args []string) error {
			t, err := s.CreateTenant(ctx, args[0], displayName)
			if err != nil {
				return err
			}
			return s.print(cmd, t, header, [][]string{row(*t)})
		})
	create.Flags().StringVar(&displayName, "display-name", "", "name shown in the console")
	return group("tenant", "Tenants",
		a.run("list", "List all tenants", cobra.NoArgs,
			func(ctx context.Context, s *session, cmd *cobra.Command, _ []string) error {
				items, err := s.ListTenants(ctx)
				if err != nil {
					return err
				}
				return table(s, cmd, items, header, row)
			}),
		create,
		a.run("delete NAME|ID", "Delete a tenant", cobra.ExactArgs(1),
			func(ctx context.Context, s *session, cmd *cobra.Command, args []string) error {
				id, err := resolve("tenant", args[0], func() ([]muxon.Tenant, error) { return s.ListTenants(ctx) },
					func(t muxon.Tenant) (string, string) { return t.ID, t.Name })
				if err != nil {
					return err
				}
				return s.DeleteTenant(ctx, id)
			}))
}

func (a *app) datacenterCmd() *cobra.Command {
	return group("datacenter", "Datacenters", append(a.capacityCmds(),
		a.run("list", "List all datacenters", cobra.NoArgs,
			func(ctx context.Context, s *session, cmd *cobra.Command, _ []string) error {
				items, err := s.ListDatacenters(ctx)
				if err != nil {
					return err
				}
				return table(s, cmd, items, []string{"ID", "NAME"},
					func(d muxon.Datacenter) []string { return []string{d.ID, d.Name} })
			}),
		a.run("granted", "List the datacenters a tenant can use, with its quotas", cobra.NoArgs,
			inTenant(func(ctx context.Context, s *session, cmd *cobra.Command, tenantID string, _ []string) error {
				items, err := s.ListGrants(ctx, tenantID)
				if err != nil {
					return err
				}
				limit := func(v *int64) string {
					if v == nil {
						return "-"
					}
					return strconv.FormatInt(*v, 10)
				}
				return table(s, cmd, items, []string{"DATACENTER", "NAME", "GRANT", "MAX CPUS", "MAX MEMORY GB", "MAX VMS"},
					func(g muxon.Grant) []string {
						l := g.Limits
						if l == nil {
							l = &muxon.Limits{}
						}
						return []string{g.Datacenter.ID, g.Datacenter.Name, g.ID, limit(l.MaxCpus), limit(l.MaxMemoryGb), limit(l.MaxVms)}
					})
			})))...)
}

func (a *app) profileCmd() *cobra.Command {
	return group("compute-profile", "Compute profiles",
		a.run("list", "List the compute profiles a tenant can use", cobra.NoArgs,
			inTenant(func(ctx context.Context, s *session, cmd *cobra.Command, tenantID string, _ []string) error {
				items, err := s.ListComputeProfiles(ctx, tenantID)
				if err != nil {
					return err
				}
				return table(s, cmd, items, []string{"ID", "NAME", "DESCRIPTION"},
					func(p muxon.ComputeProfile) []string { return []string{p.ID, p.Name, p.Description} })
			})))
}

func (a *app) vpcCmd() *cobra.Command {
	header := []string{"ID", "NAME", "CIDR", "STATUS"}
	row := func(v muxon.VPC) []string { return []string{v.ID, v.Name, v.CIDR, v.Status} }
	var in muxon.VPC
	create := a.run("create NAME", "Create a VPC", cobra.ExactArgs(1),
		inTenant(func(ctx context.Context, s *session, cmd *cobra.Command, tenantID string, args []string) error {
			in.Name = args[0]
			v, err := s.CreateVPC(ctx, tenantID, in)
			if err != nil {
				return err
			}
			return s.print(cmd, v, header, [][]string{row(*v)})
		}))
	create.Flags().StringVar(&in.CIDR, "cidr", "", "private IPv4 range, such as 10.0.0.0/16")
	create.Flags().StringVar(&in.Description, "description", "", "description")
	_ = create.MarkFlagRequired("cidr")
	return group("vpc", "Virtual private clouds",
		a.run("list", "List VPCs", cobra.NoArgs,
			inTenant(func(ctx context.Context, s *session, cmd *cobra.Command, tenantID string, _ []string) error {
				items, err := s.ListVPCs(ctx, tenantID)
				if err != nil {
					return err
				}
				return table(s, cmd, items, header, row)
			})),
		create,
		a.run("delete NAME|ID", "Delete a VPC", cobra.ExactArgs(1),
			inTenant(func(ctx context.Context, s *session, cmd *cobra.Command, tenantID string, args []string) error {
				id, err := s.vpc(ctx, tenantID, args[0])
				if err != nil {
					return err
				}
				return s.DeleteVPC(ctx, tenantID, id)
			})))
}

// inVPC resolves the tenant and the VPC given by the --vpc flag of the command.
func inVPC(fn func(ctx context.Context, s *session, cmd *cobra.Command, tenantID, vpcID string, args []string) error) handler {
	return inTenant(func(ctx context.Context, s *session, cmd *cobra.Command, tenantID string, args []string) error {
		ref, err := cmd.Flags().GetString("vpc")
		if err != nil {
			return err
		}
		vpcID, err := s.vpc(ctx, tenantID, ref)
		if err != nil {
			return err
		}
		return fn(ctx, s, cmd, tenantID, vpcID, args)
	})
}

func needsVPC(cmd *cobra.Command) *cobra.Command {
	cmd.PersistentFlags().String("vpc", "", "VPC name or ID")
	_ = cmd.MarkPersistentFlagRequired("vpc")
	return cmd
}

func (a *app) subnetCmd() *cobra.Command {
	header := []string{"ID", "NAME", "CIDR", "STATUS"}
	row := func(v muxon.Subnet) []string { return []string{v.ID, v.Name, v.CIDR, v.Status} }
	var in muxon.Subnet
	var datacenter string
	create := a.run("create NAME", "Create a subnet", cobra.ExactArgs(1),
		inVPC(func(ctx context.Context, s *session, cmd *cobra.Command, tenantID, vpcID string, args []string) error {
			dc, err := s.datacenter(ctx, tenantID, datacenter)
			if err != nil {
				return err
			}
			in.Name, in.DatacenterID = args[0], dc
			v, err := s.CreateSubnet(ctx, tenantID, vpcID, in)
			if err != nil {
				return err
			}
			return s.print(cmd, v, header, [][]string{row(*v)})
		}))
	create.Flags().StringVar(&in.CIDR, "cidr", "", "IPv4 range inside the VPC")
	create.Flags().StringVar(&datacenter, "datacenter", "", "datacenter name or ID")
	create.Flags().StringVar(&in.GatewayIP, "gateway", "", "gateway address")
	create.Flags().StringSliceVar(&in.DNSServers, "dns", nil, "DNS servers")
	create.Flags().BoolVar(&in.Public, "public", false, "public subnet")
	_ = create.MarkFlagRequired("cidr")
	_ = create.MarkFlagRequired("datacenter")
	return needsVPC(group("subnet", "Subnets",
		a.run("list", "List subnets", cobra.NoArgs,
			inVPC(func(ctx context.Context, s *session, cmd *cobra.Command, tenantID, vpcID string, _ []string) error {
				items, err := s.ListSubnets(ctx, tenantID, vpcID)
				if err != nil {
					return err
				}
				return table(s, cmd, items, header, row)
			})),
		create,
		a.run("delete NAME|ID", "Delete a subnet and wait until it is gone", cobra.ExactArgs(1),
			inVPC(func(ctx context.Context, s *session, cmd *cobra.Command, tenantID, vpcID string, args []string) error {
				id, err := resolve("subnet", args[0], func() ([]muxon.Subnet, error) { return s.ListSubnets(ctx, tenantID, vpcID) },
					func(v muxon.Subnet) (string, string) { return v.ID, v.Name })
				if err != nil {
					return err
				}
				return s.DeleteSubnet(ctx, tenantID, vpcID, id)
			}))))
}

func (a *app) securityGroupCmd() *cobra.Command {
	header := []string{"ID", "NAME", "DESCRIPTION"}
	row := func(v muxon.SecurityGroup) []string { return []string{v.ID, v.Name, v.Description} }
	ruleHeader := []string{"ID", "DIRECTION", "PROTOCOL", "PORTS", "PEER"}
	ruleRow := func(r muxon.SecurityGroupRule) []string {
		ports := "all"
		if r.PortRangeMin != nil {
			ports = strconv.FormatInt(*r.PortRangeMin, 10)
			if r.PortRangeMax != nil && *r.PortRangeMax != *r.PortRangeMin {
				ports += "-" + strconv.FormatInt(*r.PortRangeMax, 10)
			}
		}
		return []string{r.ID, r.Direction, r.Protocol, ports, first(r.CIDR, r.SourceSecurityGroupID)}
	}
	groupID := func(ctx context.Context, s *session, tenantID, vpcID, ref string) (string, error) {
		return resolve("security group", ref,
			func() ([]muxon.SecurityGroup, error) { return s.ListSecurityGroups(ctx, tenantID, vpcID) },
			func(v muxon.SecurityGroup) (string, string) { return v.ID, v.Name })
	}

	var description string
	create := a.run("create NAME", "Create a security group", cobra.ExactArgs(1),
		inVPC(func(ctx context.Context, s *session, cmd *cobra.Command, tenantID, vpcID string, args []string) error {
			v, err := s.CreateSecurityGroup(ctx, tenantID, vpcID, args[0], description)
			if err != nil {
				return err
			}
			return s.print(cmd, v, header, [][]string{row(*v)})
		}))
	create.Flags().StringVar(&description, "description", "", "description")

	var rule muxon.SecurityGroupRule
	var ports, source string
	add := a.run("add GROUP", "Add a rule to a security group", cobra.ExactArgs(1),
		inVPC(func(ctx context.Context, s *session, cmd *cobra.Command, tenantID, vpcID string, args []string) error {
			id, err := groupID(ctx, s, tenantID, vpcID, args[0])
			if err != nil {
				return err
			}
			in := rule
			in.Direction, in.Protocol = strings.ToUpper(in.Direction), strings.ToUpper(in.Protocol)
			if ports != "" {
				if in.PortRangeMin, in.PortRangeMax, err = parsePorts(ports); err != nil {
					return err
				}
			}
			if source != "" {
				if in.SourceSecurityGroupID, err = groupID(ctx, s, tenantID, vpcID, source); err != nil {
					return err
				}
			}
			r, err := s.CreateSecurityGroupRule(ctx, tenantID, vpcID, id, in)
			if err != nil {
				return err
			}
			return s.print(cmd, r, ruleHeader, [][]string{ruleRow(*r)})
		}))
	add.Flags().StringVar(&rule.Direction, "direction", "ingress", "ingress or egress")
	add.Flags().StringVar(&rule.Protocol, "protocol", "all", "tcp, udp, icmp or all")
	add.Flags().StringVar(&ports, "ports", "", "a port or a range, such as 443 or 8000-8100")
	add.Flags().StringVar(&rule.CIDR, "cidr", "", "peer addresses, such as 0.0.0.0/0")
	add.Flags().StringVar(&source, "source-group", "", "peer security group, instead of --cidr")
	add.MarkFlagsMutuallyExclusive("cidr", "source-group")

	rules := group("rule", "Rules of a security group",
		a.run("list GROUP", "List rules", cobra.ExactArgs(1),
			inVPC(func(ctx context.Context, s *session, cmd *cobra.Command, tenantID, vpcID string, args []string) error {
				id, err := groupID(ctx, s, tenantID, vpcID, args[0])
				if err != nil {
					return err
				}
				items, err := s.ListSecurityGroupRules(ctx, tenantID, vpcID, id)
				if err != nil {
					return err
				}
				return table(s, cmd, items, ruleHeader, ruleRow)
			})),
		add,
		a.run("delete GROUP RULE-ID", "Delete a rule", cobra.ExactArgs(2),
			inVPC(func(ctx context.Context, s *session, cmd *cobra.Command, tenantID, vpcID string, args []string) error {
				id, err := groupID(ctx, s, tenantID, vpcID, args[0])
				if err != nil {
					return err
				}
				return s.DeleteSecurityGroupRule(ctx, tenantID, vpcID, id, args[1])
			})))

	return needsVPC(group("security-group", "Security groups",
		a.run("list", "List security groups", cobra.NoArgs,
			inVPC(func(ctx context.Context, s *session, cmd *cobra.Command, tenantID, vpcID string, _ []string) error {
				items, err := s.ListSecurityGroups(ctx, tenantID, vpcID)
				if err != nil {
					return err
				}
				return table(s, cmd, items, header, row)
			})),
		create,
		a.run("delete NAME|ID", "Delete a security group", cobra.ExactArgs(1),
			inVPC(func(ctx context.Context, s *session, cmd *cobra.Command, tenantID, vpcID string, args []string) error {
				id, err := groupID(ctx, s, tenantID, vpcID, args[0])
				if err != nil {
					return err
				}
				return s.DeleteSecurityGroup(ctx, tenantID, vpcID, id)
			})),
		rules))
}

func parsePorts(value string) (*int64, *int64, error) {
	low, high, isRange := strings.Cut(value, "-")
	if !isRange {
		high = low
	}
	lo, err1 := strconv.ParseInt(low, 10, 64)
	hi, err2 := strconv.ParseInt(high, 10, 64)
	if err1 != nil || err2 != nil || lo < 0 || hi > 65535 || lo > hi {
		return nil, nil, fmt.Errorf("invalid ports %q: use a port or a range between 0 and 65535", value)
	}
	return &lo, &hi, nil
}

// inDatacenter resolves the tenant and the datacenter given by the --datacenter flag of the command.
func inDatacenter(fn func(ctx context.Context, s *session, cmd *cobra.Command, tenantID, dc string, args []string) error) handler {
	return inTenant(func(ctx context.Context, s *session, cmd *cobra.Command, tenantID string, args []string) error {
		ref, err := cmd.Flags().GetString("datacenter")
		if err != nil {
			return err
		}
		dc, err := s.datacenter(ctx, tenantID, ref)
		if err != nil {
			return err
		}
		return fn(ctx, s, cmd, tenantID, dc, args)
	})
}

func needsDatacenter(cmd *cobra.Command) *cobra.Command {
	cmd.PersistentFlags().String("datacenter", "", "datacenter name or ID")
	_ = cmd.MarkPersistentFlagRequired("datacenter")
	return cmd
}

func (a *app) stackCmd() *cobra.Command {
	header := []string{"ID", "NAME", "STATUS"}
	row := func(v muxon.Stack) []string { return []string{v.ID, v.Name, v.Status} }
	var description string
	create := a.run("create NAME", "Create a stack", cobra.ExactArgs(1),
		inDatacenter(func(ctx context.Context, s *session, cmd *cobra.Command, tenantID, dc string, args []string) error {
			v, err := s.CreateStack(ctx, tenantID, dc, args[0], description)
			if err != nil {
				return err
			}
			return s.print(cmd, v, header, [][]string{row(*v)})
		}))
	create.Flags().StringVar(&description, "description", "", "description")
	return needsDatacenter(group("stack", "Stacks",
		a.run("list", "List stacks", cobra.NoArgs,
			inDatacenter(func(ctx context.Context, s *session, cmd *cobra.Command, tenantID, dc string, _ []string) error {
				items, err := s.ListStacks(ctx, tenantID, dc)
				if err != nil {
					return err
				}
				return table(s, cmd, items, header, row)
			})),
		create,
		a.run("delete NAME|ID", "Delete a stack", cobra.ExactArgs(1),
			inDatacenter(func(ctx context.Context, s *session, cmd *cobra.Command, tenantID, dc string, args []string) error {
				id, err := resolve("stack", args[0], func() ([]muxon.Stack, error) {
					all, err := s.ListStacks(ctx, tenantID, dc)
					live := all[:0]
					for _, v := range all {
						if !muxon.Deleting(v.Status) {
							live = append(live, v)
						}
					}
					return live, err
				}, func(v muxon.Stack) (string, string) { return v.ID, v.Name })
				if err != nil {
					return err
				}
				return s.DeleteStack(ctx, tenantID, dc, id)
			}))))
}

func vmID(ctx context.Context, s *session, tenantID, ref string) (string, error) {
	return resolve("VM", ref, func() ([]muxon.VM, error) {
		all, err := s.ListVMs(ctx, tenantID)
		live := all[:0]
		for _, v := range all {
			if v.Status != "DELETED" {
				live = append(live, v)
			}
		}
		return live, err
	}, func(v muxon.VM) (string, string) { return v.ID, v.Name })
}

// grantID finds the tenant's access to a datacenter.
func grantID(ctx context.Context, s *session, tenantID, datacenter string) (string, error) {
	grants, err := s.ListGrants(ctx, tenantID)
	if err != nil {
		return "", err
	}
	for _, g := range grants {
		if g.Datacenter.ID == datacenter || g.Datacenter.Name == datacenter {
			return g.ID, nil
		}
	}
	return "", fmt.Errorf("the tenant has no datacenter %q; see 'muxon datacenter granted'", datacenter)
}

func (a *app) vmCmd() *cobra.Command {
	header := []string{"ID", "NAME", "STATUS", "POWER", "IP ADDRESSES"}
	row := func(v muxon.VM) []string {
		return []string{v.ID, v.Name, v.Status, v.PowerState, strings.Join(v.IPAddresses, ",")}
	}
	var wait bool
	finish := func(ctx context.Context, s *session, cmd *cobra.Command, tenantID, jobID string) error {
		if !wait {
			say(cmd, "Accepted as job %s.", jobID)
			return nil
		}
		return s.WaitForJob(ctx, tenantID, jobID)
	}

	var req muxon.VMCreate
	var datacenter, profileRef, image, stack, backupPolicy string
	var cpus, memory int64
	var disks, subnets, groups, devices []string
	var moveWhileRunning bool
	var cpuType, placementGroup, guaranteedCPUs, guaranteedMemory string
	create := a.run("create NAME", "Create a VM", cobra.ExactArgs(1),
		inTenant(func(ctx context.Context, s *session, cmd *cobra.Command, tenantID string, args []string) error {
			grant, err := grantID(ctx, s, tenantID, datacenter)
			if err != nil {
				return err
			}
			in := req
			in.Name, in.ContentItemID, in.StackID, in.GrantID = args[0], image, stack, grant
			if backupPolicy != "" {
				if in.BackupPolicyID, err = backupPolicyID(ctx, s, tenantID, backupPolicy); err != nil {
					return err
				}
			}
			if profileRef != "" {
				in.ComputeProfileID, err = resolve("compute profile", profileRef,
					func() ([]muxon.ComputeProfile, error) { return s.ListComputeProfiles(ctx, tenantID) },
					func(p muxon.ComputeProfile) (string, string) { return p.ID, p.Name })
				if err != nil {
					return err
				}
			}
			if placementGroup != "" {
				dc, err := s.datacenter(ctx, tenantID, datacenter)
				if err != nil {
					return err
				}
				if in.PlacementGroupID, err = placementGroupID(ctx, s, tenantID, dc, placementGroup); err != nil {
					return err
				}
			}
			if cmd.Flags().Changed("move-while-running") {
				in.MoveWhileRunning = &moveWhileRunning
			}
			if cpus > 0 || memory > 0 || cpuType != "" {
				in.Spec.Compute = &muxon.Compute{CPUs: cpus, MemorySizeMb: memory, CPUType: cpuType}
			}
			if guaranteedCPUs != "" || guaranteedMemory != "" {
				if in.Spec.Compute == nil {
					in.Spec.Compute = &muxon.Compute{}
				}
				if guaranteedCPUs != "" {
					if in.Spec.Compute.GuaranteedCPUs, err = parseCPUs(guaranteedCPUs); err != nil {
						return err
					}
				}
				if guaranteedMemory != "" {
					if in.Spec.Compute.GuaranteedMemoryMb, err = parseMemoryMb(guaranteedMemory); err != nil {
						return err
					}
				}
			}
			for _, d := range devices {
				device, err := parseDevice(d)
				if err != nil {
					return err
				}
				in.Spec.Devices = append(in.Spec.Devices, device)
			}
			in.Spec.Storage.Disks = []muxon.Disk{}
			for _, d := range disks {
				disk, err := parseDisk(d)
				if err != nil {
					return err
				}
				in.Spec.Storage.Disks = append(in.Spec.Storage.Disks, disk)
			}
			if len(groups) > 0 && len(subnets) == 0 {
				return fmt.Errorf("--security-group needs --subnet")
			}
			if len(subnets) > 0 {
				in.Spec.Network = &muxon.Network{}
				for i, id := range subnets {
					in.Spec.Network.NICs = append(in.Spec.Network.NICs,
						muxon.NIC{IsPrimary: i == 0, SubnetID: id, SecurityGroupIDs: groups})
				}
			}
			id, jobID, err := s.CreateVM(ctx, tenantID, in)
			if err != nil {
				return err
			}
			if err := finish(ctx, s, cmd, tenantID, jobID); err != nil {
				return fmt.Errorf("VM %s was created but is not ready: %w", id, err)
			}
			v, err := s.GetVM(ctx, tenantID, id)
			if err != nil {
				return err
			}
			return s.print(cmd, v, header, [][]string{row(*v)})
		}))
	f := create.Flags()
	f.StringVar(&datacenter, "datacenter", "", "datacenter name or ID")
	f.StringVar(&profileRef, "compute-profile", "", "compute profile name or ID")
	f.Int64Var(&cpus, "cpus", 0, "number of CPUs")
	f.Int64Var(&memory, "memory-mb", 0, "memory in MB")
	f.StringArrayVar(&disks, "disk", nil, "disk as SIZE_GB or SIZE_GB:STORAGE_CLASS; repeat for more disks")
	f.StringArrayVar(&subnets, "subnet", nil, "subnet ID of a network card; repeat for more cards, the first is primary")
	f.StringArrayVar(&groups, "security-group", nil, "security group ID for the network cards")
	f.StringVar(&image, "content-item", "", "ID of the template to start from")
	f.StringVar(&stack, "stack", "", "stack ID")
	f.StringVar(&req.Description, "description", "", "description")
	f.StringVar(&req.ApprovalNote, "approval-note", "", "note for the approver, if the VM needs approval (Enterprise)")
	f.StringVar(&backupPolicy, "backup-policy", "", "backup policy name or ID instead of the tenant's default (Enterprise)")
	f.StringVar(&placementGroup, "placement-group", "", "placement group name or ID")
	f.StringVar(&cpuType, "cpu-type", "", "name of a CPU type of the datacenter (Enterprise)")
	f.StringVar(&guaranteedCPUs, "guaranteed-cpus", "", "CPUs that the VM always gets; the share of the tenant when not given (Enterprise)")
	f.StringVar(&guaranteedMemory, "guaranteed-memory-mb", "", "memory in MB that the VM always gets; the share of the tenant when not given (Enterprise)")
	f.StringArrayVar(&devices, "device", nil, "devices of the server as TYPE or TYPE:COUNT, such as a USB dongle, or a GPU with Enterprise; repeat for more types")
	f.BoolVar(&moveWhileRunning, "move-while-running", true, moveWhileRunningHelp)
	_ = create.MarkFlagRequired("datacenter")

	cmds := []*cobra.Command{
		a.run("list", "List VMs", cobra.NoArgs,
			inTenant(func(ctx context.Context, s *session, cmd *cobra.Command, tenantID string, _ []string) error {
				items, err := s.ListVMs(ctx, tenantID)
				if err != nil {
					return err
				}
				return table(s, cmd, items, header, row)
			})),
		a.run("get NAME|ID", "Show a VM", cobra.ExactArgs(1),
			inTenant(func(ctx context.Context, s *session, cmd *cobra.Command, tenantID string, args []string) error {
				id, err := vmID(ctx, s, tenantID, args[0])
				if err != nil {
					return err
				}
				v, err := s.GetVM(ctx, tenantID, id)
				if err != nil {
					return err
				}
				return s.print(cmd, v, header, [][]string{row(*v)})
			})),
		create,
		a.vmGuaranteeCmd(),
		a.run("delete NAME|ID", "Delete a VM", cobra.ExactArgs(1),
			inTenant(func(ctx context.Context, s *session, cmd *cobra.Command, tenantID string, args []string) error {
				id, err := vmID(ctx, s, tenantID, args[0])
				if err != nil {
					return err
				}
				jobID, err := s.DeleteVM(ctx, tenantID, id)
				if err != nil {
					return err
				}
				return finish(ctx, s, cmd, tenantID, jobID)
			})),
	}
	cmds = append(cmds, a.vmDeviceCmds(finish)...)
	for _, action := range muxon.VMActions {
		cmds = append(cmds, a.run(action+" NAME|ID", strings.ToUpper(action[:1])+action[1:]+" a VM", cobra.ExactArgs(1),
			inTenant(func(ctx context.Context, s *session, cmd *cobra.Command, tenantID string, args []string) error {
				id, err := vmID(ctx, s, tenantID, args[0])
				if err != nil {
					return err
				}
				jobID, err := s.VMAction(ctx, tenantID, id, action)
				if err != nil {
					return err
				}
				return finish(ctx, s, cmd, tenantID, jobID)
			})))
	}
	c := group("vm", "Virtual machines", append(cmds, a.vmMoveCmds(&wait)...)...)
	c.PersistentFlags().BoolVar(&wait, "wait", true, "wait until the server has done the work")
	return c
}

func parseDisk(value string) (muxon.Disk, error) {
	size, class, _ := strings.Cut(value, ":")
	gb, err := strconv.ParseInt(size, 10, 64)
	if err != nil || gb <= 0 {
		return muxon.Disk{}, fmt.Errorf("invalid disk %q: use SIZE_GB or SIZE_GB:STORAGE_CLASS", value)
	}
	return muxon.Disk{SizeMb: gb * 1024, StorageClass: class}, nil
}

func (a *app) jobCmd() *cobra.Command {
	header := []string{"ID", "TYPE", "STATUS", "ON", "ERROR"}
	row := func(j muxon.Job) []string { return []string{j.ID, j.Type, j.Status, j.EntityName, j.ErrorMessage} }
	return group("job", "Jobs of a tenant",
		a.run("list", "List recent jobs", cobra.NoArgs,
			inTenant(func(ctx context.Context, s *session, cmd *cobra.Command, tenantID string, _ []string) error {
				items, err := s.ListJobs(ctx, tenantID, "")
				if err != nil {
					return err
				}
				return table(s, cmd, items, header, row)
			})),
		a.run("get ID", "Show a job", cobra.ExactArgs(1),
			inTenant(func(ctx context.Context, s *session, cmd *cobra.Command, tenantID string, args []string) error {
				j, err := s.GetJob(ctx, tenantID, args[0])
				if err != nil {
					return err
				}
				return s.print(cmd, j, header, [][]string{row(*j)})
			})))
}

func (a *app) apiCmd() *cobra.Command {
	var data string
	cmd := a.run("api METHOD PATH", "Call any API path, such as 'api GET /storage-classes'", cobra.ExactArgs(2),
		func(ctx context.Context, s *session, cmd *cobra.Command, args []string) error {
			u, err := url.Parse("/" + strings.TrimPrefix(strings.TrimPrefix(args[1], "/api/v1"), "/"))
			if err != nil {
				return err
			}
			var body any
			if data != "" {
				if !json.Valid([]byte(data)) {
					return fmt.Errorf("--data is not JSON")
				}
				body = json.RawMessage(data)
			}
			var out any
			if err := s.Do(ctx, strings.ToUpper(args[0]), u.Path, u.Query(), body, &out); err != nil {
				return err
			}
			if out == nil {
				return nil
			}
			enc := json.NewEncoder(cmd.OutOrStdout())
			enc.SetIndent("", "  ")
			return enc.Encode(out)
		})
	cmd.Flags().StringVarP(&data, "data", "d", "", "JSON request body")
	return cmd
}
