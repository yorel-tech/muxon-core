package cli

import (
	"bufio"
	"context"
	"errors"
	"fmt"
	"io"
	"os"
	"strings"
	"time"

	"github.com/spf13/cobra"

	"github.com/yorel-tech/muxon-core/clients/muxon"
)

func backupPolicyID(ctx context.Context, s *session, tenantID, ref string) (string, error) {
	return resolve("backup policy", ref, func() ([]muxon.BackupPolicy, error) {
		options, err := s.BackupOptions(ctx, tenantID)
		if err != nil {
			return nil, err
		}
		return options.Policies, nil
	}, func(p muxon.BackupPolicy) (string, string) { return p.ID, p.Name })
}

func when(t *time.Time) string {
	if t == nil {
		return ""
	}
	return t.Format(time.RFC3339)
}

func scheduleText(s muxon.BackupSchedule) string {
	switch s.Kind {
	case "HOURLY":
		return fmt.Sprintf("every %d h", s.EveryHours)
	case "WEEKLY":
		return strings.ToLower(strings.Join(s.Days, ", ")) + " " + s.Time
	}
	return "daily " + s.Time
}

// isTerminal says whether someone can answer a question.
func isTerminal(in io.Reader) bool {
	f, ok := in.(*os.File)
	if !ok {
		return false
	}
	info, err := f.Stat()
	return err == nil && info.Mode()&os.ModeCharDevice != 0
}

func (a *app) backupCmd() *cobra.Command {
	var wait bool
	finish := func(ctx context.Context, s *session, cmd *cobra.Command, tenantID, jobID string) error {
		if !wait {
			say(cmd, "Accepted as job %s.", jobID)
			return nil
		}
		return s.WaitForJob(ctx, tenantID, jobID)
	}

	policies := a.run("policies", "List the backup policies that the tenant can use", cobra.NoArgs,
		inTenant(func(ctx context.Context, s *session, cmd *cobra.Command, tenantID string, _ []string) error {
			options, err := s.BackupOptions(ctx, tenantID)
			if err != nil {
				return err
			}
			return table(s, cmd, options.Policies, []string{"ID", "NAME", "RUNS", "DEFAULT"}, func(p muxon.BackupPolicy) []string {
				runs, isDefault := scheduleText(p.Schedule), ""
				if !p.Enabled {
					runs = "off"
				}
				if p.ID == options.DefaultPolicyID {
					isDefault = "yes"
				}
				return []string{p.ID, p.Name, runs, isDefault}
			})
		}))

	list := a.run("list VM", "List the backups of a VM, the newest first", cobra.ExactArgs(1),
		inTenant(func(ctx context.Context, s *session, cmd *cobra.Command, tenantID string, args []string) error {
			id, err := vmID(ctx, s, tenantID, args[0])
			if err != nil {
				return err
			}
			b, err := s.VMBackups(ctx, tenantID, id)
			if err != nil {
				return err
			}
			rows := [][]string{}
			for _, item := range b.Backups {
				rows = append(rows, []string{item.ID, item.Kind, item.Status, when(&item.MadeAt), when(item.ExpiresAt), item.Note})
			}
			if err := s.print(cmd, b, []string{"ID", "KIND", "STATUS", "MADE", "EXPIRES", "NOTE"}, rows); err != nil || a.output == "json" {
				return err
			}
			policy := b.PolicyName
			if policy == "" {
				policy = "none"
			}
			say(cmd, "Policy: %s, status: %s", policy, b.Status)
			if b.Reason != "" {
				say(cmd, "Not backed up: %s", b.Reason)
			}
			if b.NextBackupAt != nil {
				say(cmd, "Next backup: %s", when(b.NextBackupAt))
			}
			return nil
		}))

	var none bool
	setPolicy := a.run("set-policy VM [POLICY]", "Give a VM another backup policy, or none", cobra.RangeArgs(1, 2),
		inTenant(func(ctx context.Context, s *session, cmd *cobra.Command, tenantID string, args []string) error {
			if none == (len(args) == 2) {
				return errors.New("name either a policy or --none")
			}
			id, err := vmID(ctx, s, tenantID, args[0])
			if err != nil {
				return err
			}
			policy := ""
			if !none {
				if policy, err = backupPolicyID(ctx, s, tenantID, args[1]); err != nil {
					return err
				}
			}
			return s.SetVMBackupPolicy(ctx, tenantID, id, policy)
		}))
	setPolicy.Flags().BoolVar(&none, "none", false, "make no more backups; those that exist stay")

	var manual muxon.BackupCreate
	create := a.run("create VM", "Back up a VM now", cobra.ExactArgs(1),
		inTenant(func(ctx context.Context, s *session, cmd *cobra.Command, tenantID string, args []string) error {
			id, err := vmID(ctx, s, tenantID, args[0])
			if err != nil {
				return err
			}
			backupID, jobID, err := s.BackUpVM(ctx, tenantID, id, manual)
			if err != nil {
				return err
			}
			if err := finish(ctx, s, cmd, tenantID, jobID); err != nil {
				return err
			}
			say(cmd, "Backup %s", backupID)
			return nil
		}))
	create.Flags().StringVar(&manual.Note, "note", "", "why, shown in the list")
	create.Flags().IntVar(&manual.KeepDays, "keep-days", 0, "delete it after so many days (30 when not set); a backup server can decide otherwise")

	remove := a.run("delete BACKUP_ID", "Delete a manual backup", cobra.ExactArgs(1),
		inTenant(func(ctx context.Context, s *session, cmd *cobra.Command, tenantID string, args []string) error {
			jobID, err := s.DeleteBackup(ctx, tenantID, args[0])
			if err != nil {
				return err
			}
			return finish(ctx, s, cmd, tenantID, jobID)
		}))

	deleted := a.run("deleted-vms", "List deleted VMs that can still be restored", cobra.NoArgs,
		inTenant(func(ctx context.Context, s *session, cmd *cobra.Command, tenantID string, _ []string) error {
			items, err := s.ListDeletedVMs(ctx, tenantID)
			if err != nil {
				return err
			}
			if items == nil {
				items = []muxon.DeletedVM{}
			}
			rows := [][]string{}
			for _, vm := range items {
				for _, b := range vm.Backups {
					rows = append(rows, []string{vm.Name, when(&vm.DeletedAt), b.ID, when(&b.MadeAt), when(vm.BackupsDeletedAt)})
				}
			}
			return s.print(cmd, items, []string{"VM", "DELETED", "BACKUP ID", "MADE", "BACKUPS DELETED"}, rows)
		}))

	var fresh muxon.RestoreAsNew
	var datacenter, policy string
	var subnets, groups []string
	restore := a.run("restore BACKUP_ID", "Restore a backup as a new VM", cobra.ExactArgs(1),
		inTenant(func(ctx context.Context, s *session, cmd *cobra.Command, tenantID string, args []string) error {
			in := fresh
			var err error
			if in.GrantID, err = grantID(ctx, s, tenantID, datacenter); err != nil {
				return err
			}
			if policy != "" {
				if in.BackupPolicyID, err = backupPolicyID(ctx, s, tenantID, policy); err != nil {
					return err
				}
			}
			if len(groups) > 0 && len(subnets) == 0 {
				return errors.New("--security-group needs --subnet")
			}
			for _, id := range subnets {
				in.NICs = append(in.NICs, muxon.RestoreNIC{SubnetID: id, SecurityGroupIDs: groups})
			}
			id, jobID, err := s.RestoreAsNew(ctx, tenantID, args[0], in)
			if err != nil {
				return err
			}
			if err := finish(ctx, s, cmd, tenantID, jobID); err != nil {
				return fmt.Errorf("VM %s was created but is not ready: %w", id, err)
			}
			say(cmd, "VM %s. It has the same host name and accounts inside as the old one.", id)
			return nil
		}))
	f := restore.Flags()
	f.StringVar(&fresh.Name, "name", "", "name of the new VM")
	f.StringVar(&datacenter, "datacenter", "", "datacenter name or ID, on the cluster where the backup was made")
	f.StringVar(&fresh.StorageClass, "storage-class", "", "storage class for all its disks")
	f.StringArrayVar(&subnets, "subnet", nil, "subnet ID of a new network card; repeat for more cards. Without one it has no network")
	f.StringArrayVar(&groups, "security-group", nil, "security group ID for the network cards")
	f.StringVar(&policy, "backup-policy", "", "backup policy name or ID instead of the tenant's default")
	f.BoolVar(&fresh.Start, "start", false, "start it afterwards")
	f.StringVar(&fresh.ApprovalNote, "approval-note", "", "note for the approver, if the VM needs approval")
	_ = restore.MarkFlagRequired("name")
	_ = restore.MarkFlagRequired("datacenter")

	var confirm string
	var skipBackup bool
	over := a.run("restore-over VM BACKUP_ID", "Replace a stopped VM with one of its backups", cobra.ExactArgs(2),
		inTenant(func(ctx context.Context, s *session, cmd *cobra.Command, tenantID string, args []string) error {
			id, err := vmID(ctx, s, tenantID, args[0])
			if err != nil {
				return err
			}
			vm, err := s.GetVM(ctx, tenantID, id)
			if err != nil {
				return err
			}
			name := confirm
			if name == "" {
				if !isTerminal(a.in) {
					return fmt.Errorf("this loses the current disks and all snapshots of the VM: confirm with --confirm %s", vm.Name)
				}
				say(cmd, "This loses the current disks and all snapshots of %s. Type its name to go on:", vm.Name)
				line, err := bufio.NewReader(a.in).ReadString('\n')
				if err != nil && !errors.Is(err, io.EOF) {
					return err
				}
				name = strings.TrimSpace(line)
			}
			if name != vm.Name {
				return fmt.Errorf("%q is not the name of the VM, so nothing was restored", name)
			}
			jobID, err := s.RestoreOver(ctx, tenantID, id, muxon.RestoreOver{BackupID: args[1], VMName: name, BackUpFirst: !skipBackup})
			if err != nil {
				return err
			}
			return finish(ctx, s, cmd, tenantID, jobID)
		}))
	over.Flags().StringVar(&confirm, "confirm", "", "the name of the VM, for scripts")
	over.Flags().BoolVar(&skipBackup, "skip-backup", false, "do not back up the current state first")

	c := group("backup", "Backups of VMs (Enterprise)", policies, list, setPolicy, create, remove, deleted, restore, over)
	c.PersistentFlags().BoolVar(&wait, "wait", true, "wait until the server has done the work")
	return c
}
