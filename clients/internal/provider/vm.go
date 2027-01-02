package provider

import (
	"context"
	"errors"
	"maps"
	"slices"
	"time"

	"github.com/hashicorp/terraform-plugin-framework/resource"
	"github.com/hashicorp/terraform-plugin-framework/resource/schema"
	"github.com/hashicorp/terraform-plugin-framework/resource/schema/boolplanmodifier"
	"github.com/hashicorp/terraform-plugin-framework/resource/schema/int64default"
	"github.com/hashicorp/terraform-plugin-framework/resource/schema/int64planmodifier"
	"github.com/hashicorp/terraform-plugin-framework/resource/schema/listplanmodifier"
	"github.com/hashicorp/terraform-plugin-framework/resource/schema/planmodifier"
	"github.com/hashicorp/terraform-plugin-framework/resource/schema/stringplanmodifier"
	"github.com/hashicorp/terraform-plugin-framework/types"

	"github.com/yorel-tech/muxon-core/clients/muxon"
)

// How long to wait for the server to build or remove a VM.
const vmTimeout = 30 * time.Minute

type vmResource struct{ base }

type vmModel struct {
	ID               types.String  `tfsdk:"id"`
	TenantID         types.String  `tfsdk:"tenant_id"`
	GrantID          types.String  `tfsdk:"datacenter_grant_id"`
	Name             types.String  `tfsdk:"name"`
	Description      types.String  `tfsdk:"description"`
	StackID          types.String  `tfsdk:"stack_id"`
	ContentItemID    types.String  `tfsdk:"content_item_id"`
	ComputeProfileID types.String  `tfsdk:"compute_profile_id"`
	CPUs             types.Int64   `tfsdk:"cpus"`
	MemoryMb         types.Int64   `tfsdk:"memory_mb"`
	Disks            []diskModel   `tfsdk:"disk"`
	NICs             []nicModel    `tfsdk:"network_interface"`
	BackupPolicyID   types.String  `tfsdk:"backup_policy_id"`
	PlacementGroupID types.String  `tfsdk:"placement_group_id"`
	MoveWhileRunning types.Bool    `tfsdk:"move_while_running"`
	CPUType          types.String  `tfsdk:"cpu_type"`
	GuaranteedCPUs   types.Float64 `tfsdk:"guaranteed_cpus"`
	GuaranteedMemory types.Int64   `tfsdk:"guaranteed_memory_mb"`
	Devices          []deviceModel `tfsdk:"device"`
	Status           types.String  `tfsdk:"status"`
	IPAddresses      types.List    `tfsdk:"ip_addresses"`
}

type diskModel struct {
	SizeGb       types.Int64  `tfsdk:"size_gb"`
	StorageClass types.String `tfsdk:"storage_class"`
}

type deviceModel struct {
	Type  types.String `tfsdk:"type"`
	Count types.Int64  `tfsdk:"count"`
}

type nicModel struct {
	SubnetID         types.String `tfsdk:"subnet_id"`
	SecurityGroupIDs types.List   `tfsdk:"security_group_ids"`
}

func newVMResource() resource.Resource { return &vmResource{} }

func (r *vmResource) Metadata(_ context.Context, req resource.MetadataRequest, resp *resource.MetadataResponse) {
	resp.TypeName = req.ProviderTypeName + "_vm"
}

func (r *vmResource) Schema(_ context.Context, _ resource.SchemaRequest, resp *resource.SchemaResponse) {
	size := func(desc string) schema.Int64Attribute {
		return schema.Int64Attribute{Optional: true, Computed: true, Description: desc,
			PlanModifiers: []planmodifier.Int64{int64planmodifier.UseStateForUnknown(), int64planmodifier.RequiresReplaceIfConfigured()}}
	}
	replaceList := []planmodifier.List{listplanmodifier.RequiresReplace()}
	resp.Schema = schema.Schema{
		Description: "A virtual machine. Apart from the description, the backup policy, the placement group, the guarantee, the devices and move_while_running, every change replaces it.",
		Attributes: map[string]schema.Attribute{
			"id":                  idAttr(),
			"tenant_id":           fixed("Tenant ID."),
			"datacenter_grant_id": fixed("ID of the tenant's datacenter grant."),
			"name":                fixed("Name."),
			"description":         schema.StringAttribute{Optional: true},
			"stack_id":            optionalFixed("Stack ID."),
			"content_item_id":     optionalFixed("Template to start from."),
			"compute_profile_id":  optionalFixed("Compute profile that gives the size."),
			"cpus":                size("Number of CPUs. Taken from the profile or template when unset."),
			"memory_mb":           size("Memory in MB. Taken from the profile or template when unset."),
			"backup_policy_id": schema.StringAttribute{Optional: true, Computed: true,
				Description:   "Backup policy (Enterprise). New VMs get the default of the tenant when unset, and an empty text means no backups.",
				PlanModifiers: []planmodifier.String{stringplanmodifier.UseStateForUnknown()}},
			"placement_group_id": schema.StringAttribute{Optional: true,
				Description: "Placement group. A change does not move the VM."},
			"move_while_running": schema.BoolAttribute{Optional: true, Computed: true,
				Description: "Whether the VM may be moved to another server while it runs, which can pause it for a moment. " +
					"True when unset, and always false for a VM with devices.",
				PlanModifiers: []planmodifier.Bool{boolplanmodifier.UseStateForUnknown()}},
			"cpu_type": schema.StringAttribute{Optional: true, Computed: true,
				Description:   "Name of a CPU type of the datacenter (Enterprise). The default of the datacenter when unset.",
				PlanModifiers: []planmodifier.String{stringplanmodifier.UseStateForUnknown(), stringplanmodifier.RequiresReplaceIfConfigured()}},
			"guaranteed_cpus": schema.Float64Attribute{Optional: true,
				Description: "CPUs that the VM always gets (Enterprise). The share of its tenant when unset."},
			"guaranteed_memory_mb": schema.Int64Attribute{Optional: true,
				Description: "Memory in MB that the VM always gets (Enterprise). The share of its tenant when unset."},
			"status": schema.StringAttribute{Computed: true,
				PlanModifiers: []planmodifier.String{stringplanmodifier.UseStateForUnknown()}},
			"ip_addresses": schema.ListAttribute{Computed: true, ElementType: types.StringType,
				PlanModifiers: []planmodifier.List{listplanmodifier.UseStateForUnknown()}},
		},
		Blocks: map[string]schema.Block{
			"disk": schema.ListNestedBlock{
				Description:   "Disks in the order the guest sees them. The VM boots from the first.",
				PlanModifiers: replaceList,
				NestedObject: schema.NestedBlockObject{Attributes: map[string]schema.Attribute{
					"size_gb":       schema.Int64Attribute{Required: true},
					"storage_class": schema.StringAttribute{Optional: true},
				}},
			},
			"device": schema.ListNestedBlock{
				Description: "Devices of the server: USB, and with Enterprise also PCI devices such as GPUs. " +
					"A change adds and removes them. The VM has to be stopped for a PCI device, and the provider does not stop it.",
				NestedObject: schema.NestedBlockObject{Attributes: map[string]schema.Attribute{
					"type":  schema.StringAttribute{Required: true, Description: "Name of a device type of the datacenter."},
					"count": schema.Int64Attribute{Optional: true, Computed: true, Default: int64default.StaticInt64(1), Description: "How many. 1 when unset."},
				}},
			},
			"network_interface": schema.ListNestedBlock{
				Description:   "Network cards. The first is the primary one.",
				PlanModifiers: replaceList,
				NestedObject: schema.NestedBlockObject{Attributes: map[string]schema.Attribute{
					"subnet_id":          schema.StringAttribute{Required: true},
					"security_group_ids": schema.ListAttribute{Optional: true, ElementType: types.StringType},
				}},
			},
		},
	}
}

func (m *vmModel) request(ctx context.Context) (muxon.VMCreate, error) {
	req := muxon.VMCreate{
		Name: m.Name.ValueString(), Description: m.Description.ValueString(), GrantID: m.GrantID.ValueString(),
		StackID: m.StackID.ValueString(), ContentItemID: m.ContentItemID.ValueString(),
		ComputeProfileID: m.ComputeProfileID.ValueString(), BackupPolicyID: m.BackupPolicyID.ValueString(),
		PlacementGroupID: m.PlacementGroupID.ValueString(),
		Spec:             muxon.VMSpec{Storage: muxon.Storage{Disks: []muxon.Disk{}}},
	}
	if !m.MoveWhileRunning.IsUnknown() {
		req.MoveWhileRunning = m.MoveWhileRunning.ValueBoolPointer()
	}
	if c := (muxon.Compute{CPUs: m.CPUs.ValueInt64(), MemorySizeMb: m.MemoryMb.ValueInt64(), CPUType: m.CPUType.ValueString(),
		GuaranteedCPUs: m.GuaranteedCPUs.ValueFloat64Pointer(), GuaranteedMemoryMb: m.GuaranteedMemory.ValueInt64Pointer()}); c != (muxon.Compute{}) {
		req.Spec.Compute = &c
	}
	for _, d := range m.Disks {
		req.Spec.Storage.Disks = append(req.Spec.Storage.Disks,
			muxon.Disk{SizeMb: d.SizeGb.ValueInt64() * 1024, StorageClass: d.StorageClass.ValueString()})
	}
	for _, d := range m.Devices {
		req.Spec.Devices = append(req.Spec.Devices, muxon.Device{Type: d.Type.ValueString(), Count: d.Count.ValueInt64()})
	}
	for i, n := range m.NICs {
		nic := muxon.NIC{IsPrimary: i == 0, SubnetID: n.SubnetID.ValueString()}
		if !n.SecurityGroupIDs.IsNull() {
			if d := n.SecurityGroupIDs.ElementsAs(ctx, &nic.SecurityGroupIDs, false); d.HasError() {
				return req, errorFrom(d)
			}
		}
		if req.Spec.Network == nil {
			req.Spec.Network = &muxon.Network{}
		}
		req.Spec.Network.NICs = append(req.Spec.Network.NICs, nic)
	}
	return req, nil
}

// deviceCounts is how many devices of each type the blocks ask for.
func deviceCounts(blocks []deviceModel) map[string]int64 {
	counts := map[string]int64{}
	for _, d := range blocks {
		if n := d.Count.ValueInt64(); n > 0 {
			counts[d.Type.ValueString()] += n
		}
	}
	return counts
}

func deviceBlocks(devices []muxon.Device) []deviceModel {
	var blocks []deviceModel
	for _, d := range devices {
		blocks = append(blocks, deviceModel{Type: types.StringValue(d.Type), Count: types.Int64Value(max(d.Count, 1))})
	}
	return blocks
}

// changeDevices removes and then adds devices, until the VM has what is wanted.
func (r *vmResource) changeDevices(ctx context.Context, tenant, id string, wanted map[string]int64) error {
	vm, err := r.client.GetVM(ctx, tenant, id)
	if err != nil {
		return err
	}
	missing := maps.Clone(wanted)
	var extra []muxon.VMDevice
	for _, d := range vm.Devices {
		if d.State == "removing" {
			continue
		}
		if missing[d.Type] > 0 {
			missing[d.Type]--
		} else {
			extra = append(extra, d)
		}
	}
	for _, d := range extra {
		jobID, err := r.client.RemoveVMDevice(ctx, tenant, id, d.Slot)
		if err == nil {
			err = r.client.WaitForJob(ctx, tenant, jobID)
		}
		if err != nil {
			return err
		}
	}
	for _, name := range slices.Sorted(maps.Keys(missing)) {
		for range missing[name] {
			jobID, err := r.client.AddVMDevice(ctx, tenant, id, name, "")
			if err == nil {
				err = r.client.WaitForJob(ctx, tenant, jobID)
			}
			if err != nil {
				return err
			}
		}
	}
	return nil
}

// set copies what the server knows. Disks and network cards stay as configured: they cannot change.
func (m *vmModel) set(ctx context.Context, v *muxon.VM) error {
	m.ID, m.Name, m.Status = types.StringValue(v.ID), types.StringValue(v.Name), types.StringValue(v.Status)
	m.Description = keep(m.Description, v.Description)
	policy := ""
	if v.Backup != nil {
		policy = v.Backup.PolicyID
	}
	m.BackupPolicyID = keep(m.BackupPolicyID, policy)
	group := ""
	if v.PlacementGroup != nil {
		group = v.PlacementGroup.ID
	}
	m.PlacementGroupID = keep(m.PlacementGroupID, group)
	if v.MoveWhileRunning != nil || m.MoveWhileRunning.IsUnknown() {
		m.MoveWhileRunning = types.BoolPointerValue(v.MoveWhileRunning)
	}
	cpus, memory := v.OwnGuarantee()
	m.GuaranteedCPUs, m.GuaranteedMemory = types.Float64PointerValue(cpus), types.Int64PointerValue(memory)
	if v.Spec != nil && v.Spec.Compute != nil && v.Spec.Compute.CPUType != "" {
		m.CPUType = types.StringValue(v.Spec.Compute.CPUType)
	} else if m.CPUType.IsUnknown() {
		m.CPUType = types.StringNull()
	}
	// The blocks stay as they were written, unless the VM has other devices.
	if v.Spec != nil && !maps.Equal(deviceCounts(m.Devices), deviceCounts(deviceBlocks(v.Spec.Devices))) {
		m.Devices = deviceBlocks(v.Spec.Devices)
	}
	if v.GrantID != "" {
		m.GrantID = types.StringValue(v.GrantID)
	}
	if v.Spec != nil && v.Spec.Compute != nil && v.Spec.Compute.CPUs > 0 {
		m.CPUs = types.Int64Value(v.Spec.Compute.CPUs)
	} else if m.CPUs.IsUnknown() {
		m.CPUs = types.Int64Null()
	}
	if v.Spec != nil && v.Spec.Compute != nil && v.Spec.Compute.MemorySizeMb > 0 {
		m.MemoryMb = types.Int64Value(v.Spec.Compute.MemorySizeMb)
	} else if m.MemoryMb.IsUnknown() {
		m.MemoryMb = types.Int64Null()
	}
	ips := v.IPAddresses
	if ips == nil {
		ips = []string{}
	}
	list, d := types.ListValueFrom(ctx, types.StringType, ips)
	if d.HasError() {
		return errorFrom(d)
	}
	m.IPAddresses = list
	return nil
}

func (r *vmResource) Create(ctx context.Context, req resource.CreateRequest, resp *resource.CreateResponse) {
	var m vmModel
	resp.Diagnostics.Append(req.Plan.Get(ctx, &m)...)
	if resp.Diagnostics.HasError() {
		return
	}
	ctx, cancel := context.WithTimeout(ctx, vmTimeout)
	defer cancel()
	in, err := m.request(ctx)
	if err != nil {
		resp.Diagnostics.AddError("Invalid VM", err.Error())
		return
	}
	tenant := m.TenantID.ValueString()
	noBackups := !m.BackupPolicyID.IsNull() && !m.BackupPolicyID.IsUnknown() && m.BackupPolicyID.ValueString() == ""
	id, jobID, err := r.client.CreateVM(ctx, tenant, in)
	var held *muxon.HeldError
	if errors.As(err, &held) {
		resp.Diagnostics.AddError("The VM needs approval", held.Error()+
			".\n\nTerraform does not wait for it. Once it is approved, import the VM: "+
			"\"muxon approval get "+held.RequestID+"\" shows its ID. Applying again before then is refused.")
		return
	}
	if err != nil {
		resp.Diagnostics.AddError("Cannot create the VM", err.Error())
		return
	}
	// The VM exists from here on. Record it first, so that a failure leaves it known to Terraform.
	if err := m.set(ctx, &muxon.VM{ID: id, Name: in.Name, Description: in.Description, Status: "PENDING",
		MoveWhileRunning: in.MoveWhileRunning,
		Backup:           &muxon.VMBackupSummary{PolicyID: in.BackupPolicyID},
		PlacementGroup:   &muxon.VMPlacementGroup{ID: in.PlacementGroupID}}); err != nil {
		resp.Diagnostics.AddError("Cannot create the VM", err.Error())
		return
	}
	resp.Diagnostics.Append(resp.State.Set(ctx, &m)...)
	if err := r.client.WaitForJob(ctx, tenant, jobID); err != nil {
		resp.Diagnostics.AddError("The VM was not built", err.Error())
		return
	}
	v, err := r.client.GetVM(ctx, tenant, id)
	if err == nil && noBackups && v.Backup != nil && v.Backup.PolicyID != "" {
		// The default of the tenant applied, because a request for a new VM cannot refuse it.
		if err = r.client.SetVMBackupPolicy(ctx, tenant, id, ""); err == nil {
			v.Backup.PolicyID = ""
		}
	}
	if err == nil {
		err = m.set(ctx, v)
	}
	if err != nil {
		resp.Diagnostics.AddError("Cannot read the new VM", err.Error())
		return
	}
	resp.Diagnostics.Append(resp.State.Set(ctx, &m)...)
}

func (r *vmResource) Read(ctx context.Context, req resource.ReadRequest, resp *resource.ReadResponse) {
	var m vmModel
	resp.Diagnostics.Append(req.State.Get(ctx, &m)...)
	if resp.Diagnostics.HasError() {
		return
	}
	v, err := r.client.GetVM(ctx, m.TenantID.ValueString(), m.ID.ValueString())
	if err == nil && v.Status == "DELETED" {
		err = muxon.ErrNotFound
	}
	if gone(ctx, err, resp, "VM") {
		return
	}
	// After an import there is no configuration to keep, so take the hardware from the server.
	if m.Disks == nil && m.NICs == nil && m.Devices == nil && m.Name.IsNull() && v.Spec != nil {
		m.fromSpec(ctx, v.Spec)
		m.ContentItemID = optString(v.ContentItemID)
	}
	if err := m.set(ctx, v); err != nil {
		resp.Diagnostics.AddError("Cannot read the VM", err.Error())
		return
	}
	resp.Diagnostics.Append(resp.State.Set(ctx, &m)...)
}

func (m *vmModel) fromSpec(ctx context.Context, spec *muxon.VMSpec) {
	for _, d := range spec.Storage.Disks {
		m.Disks = append(m.Disks, diskModel{SizeGb: types.Int64Value(d.SizeMb / 1024), StorageClass: optString(d.StorageClass)})
	}
	m.Devices = deviceBlocks(spec.Devices)
	if spec.Network == nil {
		return
	}
	for _, n := range spec.Network.NICs {
		if n.SubnetID == "" {
			continue
		}
		groups := types.ListNull(types.StringType)
		if len(n.SecurityGroupIDs) > 0 {
			groups, _ = types.ListValueFrom(ctx, types.StringType, n.SecurityGroupIDs)
		}
		m.NICs = append(m.NICs, nicModel{SubnetID: types.StringValue(n.SubnetID), SecurityGroupIDs: groups})
	}
}

func (r *vmResource) Update(ctx context.Context, req resource.UpdateRequest, resp *resource.UpdateResponse) {
	var m, old vmModel
	resp.Diagnostics.Append(req.Plan.Get(ctx, &m)...)
	resp.Diagnostics.Append(req.State.Get(ctx, &old)...)
	if resp.Diagnostics.HasError() {
		return
	}
	tenant, id := m.TenantID.ValueString(), m.ID.ValueString()
	if policy := m.BackupPolicyID.ValueString(); !m.BackupPolicyID.IsUnknown() && policy != old.BackupPolicyID.ValueString() {
		if err := r.client.SetVMBackupPolicy(ctx, tenant, id, policy); err != nil {
			resp.Diagnostics.AddError("Cannot change the backup policy of the VM", err.Error())
			return
		}
	}
	if group := m.PlacementGroupID.ValueString(); group != old.PlacementGroupID.ValueString() {
		vm, err := r.client.GetVM(ctx, tenant, id)
		if err == nil {
			err = r.client.SetVMPlacementGroup(ctx, tenant, vm, group)
		}
		if err != nil {
			resp.Diagnostics.AddError("Cannot change the placement group of the VM", err.Error())
			return
		}
	}
	if !m.MoveWhileRunning.IsUnknown() && !m.MoveWhileRunning.IsNull() && !m.MoveWhileRunning.Equal(old.MoveWhileRunning) {
		if err := r.client.SetVMMoveWhileRunning(ctx, tenant, id, m.MoveWhileRunning.ValueBool()); err != nil {
			resp.Diagnostics.AddError("Cannot change whether the VM may move while it runs", err.Error())
			return
		}
	}
	if !m.GuaranteedCPUs.Equal(old.GuaranteedCPUs) || !m.GuaranteedMemory.Equal(old.GuaranteedMemory) {
		if _, err := r.client.SetVMGuarantee(ctx, tenant, id,
			m.GuaranteedCPUs.ValueFloat64Pointer(), m.GuaranteedMemory.ValueInt64Pointer()); err != nil {
			resp.Diagnostics.AddError("Cannot change the guarantee of the VM", err.Error())
			return
		}
	}
	if err := r.client.SetVMDescription(ctx, tenant, id, m.Description.ValueString()); err != nil {
		resp.Diagnostics.AddError("Cannot update the VM", err.Error())
		return
	}
	if wanted := deviceCounts(m.Devices); !maps.Equal(wanted, deviceCounts(old.Devices)) {
		ctx, cancel := context.WithTimeout(ctx, vmTimeout)
		defer cancel()
		// What was changed before an error shows when Terraform reads the VM again.
		if err := r.changeDevices(ctx, tenant, id, wanted); err != nil {
			resp.Diagnostics.AddError("Cannot change the devices of the VM", err.Error())
			return
		}
	}
	v, err := r.client.GetVM(ctx, tenant, id)
	if err == nil {
		err = m.set(ctx, v)
	}
	if err != nil {
		resp.Diagnostics.AddError("Cannot read the VM", err.Error())
		return
	}
	resp.Diagnostics.Append(resp.State.Set(ctx, &m)...)
}

func (r *vmResource) Delete(ctx context.Context, req resource.DeleteRequest, resp *resource.DeleteResponse) {
	var m vmModel
	resp.Diagnostics.Append(req.State.Get(ctx, &m)...)
	if resp.Diagnostics.HasError() {
		return
	}
	ctx, cancel := context.WithTimeout(ctx, vmTimeout)
	defer cancel()
	tenant := m.TenantID.ValueString()
	jobID, err := r.client.DeleteVM(ctx, tenant, m.ID.ValueString())
	if err == nil {
		err = r.client.WaitForJob(ctx, tenant, jobID)
	}
	deleted(&resp.Diagnostics, err, "VM")
}

func (r *vmResource) ImportState(ctx context.Context, req resource.ImportStateRequest, resp *resource.ImportStateResponse) {
	setImport(ctx, req, resp, "tenant_id", "id")
}
