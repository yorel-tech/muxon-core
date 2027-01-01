package provider

import (
	"context"

	"github.com/hashicorp/terraform-plugin-framework/resource"
	"github.com/hashicorp/terraform-plugin-framework/resource/schema"
	"github.com/hashicorp/terraform-plugin-framework/resource/schema/planmodifier"
	"github.com/hashicorp/terraform-plugin-framework/resource/schema/stringplanmodifier"
	"github.com/hashicorp/terraform-plugin-framework/types"

	"github.com/yorel-tech/muxon-core/clients/muxon"
)

// Tenant

type tenantResource struct{ base }

type tenantModel struct {
	ID          types.String `tfsdk:"id"`
	Name        types.String `tfsdk:"name"`
	DisplayName types.String `tfsdk:"display_name"`
}

func newTenantResource() resource.Resource { return &tenantResource{} }

func (r *tenantResource) Metadata(_ context.Context, req resource.MetadataRequest, resp *resource.MetadataResponse) {
	resp.TypeName = req.ProviderTypeName + "_tenant"
}

func (r *tenantResource) Schema(_ context.Context, _ resource.SchemaRequest, resp *resource.SchemaResponse) {
	resp.Schema = schema.Schema{
		Description: "A tenant. Needs a system role.",
		Attributes: map[string]schema.Attribute{
			"id":   idAttr(),
			"name": fixed("Name of the tenant."),
			"display_name": schema.StringAttribute{Optional: true, Computed: true, Description: "Name shown in the console.",
				PlanModifiers: []planmodifier.String{stringplanmodifier.UseStateForUnknown()}},
		},
	}
}

func (m *tenantModel) set(t *muxon.Tenant) {
	m.ID, m.Name, m.DisplayName = types.StringValue(t.ID), types.StringValue(t.Name), keep(m.DisplayName, t.DisplayName)
}

func (r *tenantResource) Create(ctx context.Context, req resource.CreateRequest, resp *resource.CreateResponse) {
	var m tenantModel
	resp.Diagnostics.Append(req.Plan.Get(ctx, &m)...)
	if resp.Diagnostics.HasError() {
		return
	}
	t, err := r.client.CreateTenant(ctx, m.Name.ValueString(), m.DisplayName.ValueString())
	if err != nil {
		resp.Diagnostics.AddError("Cannot create the tenant", err.Error())
		return
	}
	m.set(t)
	resp.Diagnostics.Append(resp.State.Set(ctx, &m)...)
}

func (r *tenantResource) Read(ctx context.Context, req resource.ReadRequest, resp *resource.ReadResponse) {
	var m tenantModel
	resp.Diagnostics.Append(req.State.Get(ctx, &m)...)
	if resp.Diagnostics.HasError() {
		return
	}
	t, err := r.client.GetTenant(ctx, m.ID.ValueString())
	if gone(ctx, err, resp, "tenant") {
		return
	}
	m.set(t)
	resp.Diagnostics.Append(resp.State.Set(ctx, &m)...)
}

func (r *tenantResource) Update(ctx context.Context, req resource.UpdateRequest, resp *resource.UpdateResponse) {
	var m tenantModel
	resp.Diagnostics.Append(req.Plan.Get(ctx, &m)...)
	if resp.Diagnostics.HasError() {
		return
	}
	t, err := r.client.UpdateTenant(ctx, m.ID.ValueString(), m.DisplayName.ValueString())
	if err != nil {
		resp.Diagnostics.AddError("Cannot update the tenant", err.Error())
		return
	}
	m.set(t)
	resp.Diagnostics.Append(resp.State.Set(ctx, &m)...)
}

func (r *tenantResource) Delete(ctx context.Context, req resource.DeleteRequest, resp *resource.DeleteResponse) {
	var m tenantModel
	resp.Diagnostics.Append(req.State.Get(ctx, &m)...)
	if resp.Diagnostics.HasError() {
		return
	}
	deleted(&resp.Diagnostics, r.client.DeleteTenant(ctx, m.ID.ValueString()), "tenant")
}

func (r *tenantResource) ImportState(ctx context.Context, req resource.ImportStateRequest, resp *resource.ImportStateResponse) {
	setImport(ctx, req, resp, "id")
}

// Datacenter grant

type grantResource struct{ base }

type grantModel struct {
	ID            types.String `tfsdk:"id"`
	TenantID      types.String `tfsdk:"tenant_id"`
	DatacenterID  types.String `tfsdk:"datacenter_id"`
	MaxCPUs       types.Int64  `tfsdk:"max_cpus"`
	MaxMemoryGb   types.Int64  `tfsdk:"max_memory_gb"`
	MaxStorageGb  types.Int64  `tfsdk:"max_storage_gb"`
	MaxVMs        types.Int64  `tfsdk:"max_vms"`
	CPUPercent    types.Int64  `tfsdk:"guaranteed_cpu_percent"`
	MemoryPercent types.Int64  `tfsdk:"guaranteed_memory_percent"`
	StorageClass  types.Map    `tfsdk:"storage_class_limits_gb"`
	Devices       types.Map    `tfsdk:"max_devices"`
}

func newGrantResource() resource.Resource { return &grantResource{} }

func (r *grantResource) Metadata(_ context.Context, req resource.MetadataRequest, resp *resource.MetadataResponse) {
	resp.TypeName = req.ProviderTypeName + "_datacenter_grant"
}

func (r *grantResource) Schema(_ context.Context, _ resource.SchemaRequest, resp *resource.SchemaResponse) {
	limit := func(desc string) schema.Int64Attribute {
		return schema.Int64Attribute{Optional: true, Description: desc + " No limit when unset."}
	}
	resp.Schema = schema.Schema{
		Description: "A tenant's access to a datacenter, with its quotas. Needs a system role.",
		Attributes: map[string]schema.Attribute{
			"id":             idAttr(),
			"tenant_id":      fixed("Tenant ID."),
			"datacenter_id":  fixed("Datacenter ID."),
			"max_cpus":       limit("Most virtual CPUs."),
			"max_memory_gb":  limit("Most memory in GB."),
			"max_storage_gb": limit("Most storage in GB."),
			"max_vms":        limit("Most VMs."),
			"guaranteed_cpu_percent": schema.Int64Attribute{Optional: true,
				Description: "Part of max_cpus that is always there for the tenant, 0 to 100 (Enterprise)."},
			"guaranteed_memory_percent": schema.Int64Attribute{Optional: true,
				Description: "Part of max_memory_gb that is always there for the tenant, 0 to 100 (Enterprise). The datacenter needs a memory ratio."},
			"storage_class_limits_gb": schema.MapAttribute{Optional: true, ElementType: types.Int64Type,
				Description: "Most storage in GB for each storage class."},
			"max_devices": schema.MapAttribute{Optional: true, ElementType: types.Int64Type,
				Description: "Most devices of each device type (Enterprise). A type that is left out gives none."},
		},
	}
}

func (m *grantModel) limits(ctx context.Context) (*muxon.Limits, error) {
	l := &muxon.Limits{
		MaxCpus: m.MaxCPUs.ValueInt64Pointer(), MaxMemoryGb: m.MaxMemoryGb.ValueInt64Pointer(),
		MaxStorageGb: m.MaxStorageGb.ValueInt64Pointer(), MaxVms: m.MaxVMs.ValueInt64Pointer(),
	}
	if !m.StorageClass.IsNull() {
		if d := m.StorageClass.ElementsAs(ctx, &l.StorageClassLimitsGb, false); d.HasError() {
			return nil, errorFrom(d)
		}
	}
	if !m.Devices.IsNull() {
		if d := m.Devices.ElementsAs(ctx, &l.Devices, false); d.HasError() {
			return nil, errorFrom(d)
		}
	}
	return l, nil
}

// limitMap treats an empty map and unset as the same.
func limitMap(ctx context.Context, prior types.Map, limits map[string]int64) (types.Map, error) {
	if len(limits) == 0 && (prior.IsNull() || len(prior.Elements()) > 0) {
		return types.MapNull(types.Int64Type), nil
	}
	v, d := types.MapValueFrom(ctx, types.Int64Type, limits)
	if d.HasError() {
		return v, errorFrom(d)
	}
	return v, nil
}

// percent treats 0 and unset as the same.
func percent(prior types.Int64, value int64) types.Int64 {
	if value == 0 && prior.ValueInt64() == 0 {
		return prior
	}
	if value == 0 {
		return types.Int64Null()
	}
	return types.Int64Value(value)
}

func (m *grantModel) guarantee(ctx context.Context, c *muxon.Client) error {
	_, err := c.SetGrantGuarantee(ctx, m.TenantID.ValueString(), m.DatacenterID.ValueString(),
		m.CPUPercent.ValueInt64(), m.MemoryPercent.ValueInt64())
	return err
}

func (m *grantModel) set(ctx context.Context, g *muxon.Grant) error {
	l := g.Limits
	if l == nil {
		l = &muxon.Limits{}
	}
	m.ID = types.StringValue(g.ID)
	m.TenantID, m.DatacenterID = types.StringValue(g.Tenant.ID), types.StringValue(g.Datacenter.ID)
	m.MaxCPUs, m.MaxMemoryGb = types.Int64PointerValue(l.MaxCpus), types.Int64PointerValue(l.MaxMemoryGb)
	m.MaxStorageGb, m.MaxVMs = types.Int64PointerValue(l.MaxStorageGb), types.Int64PointerValue(l.MaxVms)
	guarantee := g.Guarantee
	if guarantee == nil {
		guarantee = &muxon.GrantGuarantee{}
	}
	m.CPUPercent, m.MemoryPercent = percent(m.CPUPercent, guarantee.CPUPercent), percent(m.MemoryPercent, guarantee.MemoryPercent)
	var err error
	if m.StorageClass, err = limitMap(ctx, m.StorageClass, l.StorageClassLimitsGb); err != nil {
		return err
	}
	m.Devices, err = limitMap(ctx, m.Devices, l.Devices)
	return err
}

func (r *grantResource) Create(ctx context.Context, req resource.CreateRequest, resp *resource.CreateResponse) {
	var m grantModel
	resp.Diagnostics.Append(req.Plan.Get(ctx, &m)...)
	if resp.Diagnostics.HasError() {
		return
	}
	limits, err := m.limits(ctx)
	planned := m
	if err == nil {
		var g *muxon.Grant
		if g, err = r.client.CreateGrant(ctx, m.TenantID.ValueString(), m.DatacenterID.ValueString(), limits); err == nil {
			err = m.set(ctx, g)
		}
	}
	if err != nil {
		resp.Diagnostics.AddError("Cannot grant the datacenter", err.Error())
		return
	}
	if planned.CPUPercent.ValueInt64() > 0 || planned.MemoryPercent.ValueInt64() > 0 {
		if err := planned.guarantee(ctx, r.client); err != nil {
			// The grant exists, so keep it in the state.
			resp.Diagnostics.Append(resp.State.Set(ctx, &m)...)
			resp.Diagnostics.AddError("Cannot guarantee a part of the datacenter", err.Error())
			return
		}
	}
	m.CPUPercent, m.MemoryPercent = planned.CPUPercent, planned.MemoryPercent
	resp.Diagnostics.Append(resp.State.Set(ctx, &m)...)
}

func (r *grantResource) Read(ctx context.Context, req resource.ReadRequest, resp *resource.ReadResponse) {
	var m grantModel
	resp.Diagnostics.Append(req.State.Get(ctx, &m)...)
	if resp.Diagnostics.HasError() {
		return
	}
	g, err := r.client.GetGrant(ctx, m.TenantID.ValueString(), m.DatacenterID.ValueString())
	if gone(ctx, err, resp, "datacenter grant") {
		return
	}
	if err := m.set(ctx, g); err != nil {
		resp.Diagnostics.AddError("Cannot read the datacenter grant", err.Error())
		return
	}
	resp.Diagnostics.Append(resp.State.Set(ctx, &m)...)
}

func (r *grantResource) Update(ctx context.Context, req resource.UpdateRequest, resp *resource.UpdateResponse) {
	var m, old grantModel
	resp.Diagnostics.Append(req.Plan.Get(ctx, &m)...)
	resp.Diagnostics.Append(req.State.Get(ctx, &old)...)
	if resp.Diagnostics.HasError() {
		return
	}
	cpu, memory := m.CPUPercent.ValueInt64(), m.MemoryPercent.ValueInt64()
	oldCPU, oldMemory := old.CPUPercent.ValueInt64(), old.MemoryPercent.ValueInt64()
	changed := cpu != oldCPU || memory != oldMemory
	// A limit can only go once nothing of it is guaranteed, and has to be there before.
	smaller := cpu <= oldCPU && memory <= oldMemory
	limits, err := m.limits(ctx)
	if err == nil && changed && smaller {
		err = m.guarantee(ctx, r.client)
	}
	if err == nil {
		_, err = r.client.UpdateGrantLimits(ctx, m.TenantID.ValueString(), m.DatacenterID.ValueString(), limits)
	}
	if err == nil && changed && !smaller {
		err = m.guarantee(ctx, r.client)
	}
	if err == nil {
		var g *muxon.Grant
		if g, err = r.client.GetGrant(ctx, m.TenantID.ValueString(), m.DatacenterID.ValueString()); err == nil {
			err = m.set(ctx, g)
		}
	}
	if err != nil {
		resp.Diagnostics.AddError("Cannot update the datacenter grant", err.Error())
		return
	}
	resp.Diagnostics.Append(resp.State.Set(ctx, &m)...)
}

func (r *grantResource) Delete(ctx context.Context, req resource.DeleteRequest, resp *resource.DeleteResponse) {
	var m grantModel
	resp.Diagnostics.Append(req.State.Get(ctx, &m)...)
	if resp.Diagnostics.HasError() {
		return
	}
	deleted(&resp.Diagnostics, r.client.DeleteGrant(ctx, m.TenantID.ValueString(), m.DatacenterID.ValueString()), "datacenter grant")
}

func (r *grantResource) ImportState(ctx context.Context, req resource.ImportStateRequest, resp *resource.ImportStateResponse) {
	setImport(ctx, req, resp, "tenant_id", "datacenter_id")
}
