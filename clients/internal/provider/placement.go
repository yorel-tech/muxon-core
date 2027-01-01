package provider

import (
	"context"

	"github.com/hashicorp/terraform-plugin-framework/resource"
	"github.com/hashicorp/terraform-plugin-framework/resource/schema"
	"github.com/hashicorp/terraform-plugin-framework/resource/schema/stringdefault"
	"github.com/hashicorp/terraform-plugin-framework/types"

	"github.com/yorel-tech/muxon-core/clients/muxon"
)

type placementGroupResource struct{ base }

type placementGroupModel struct {
	ID           types.String `tfsdk:"id"`
	TenantID     types.String `tfsdk:"tenant_id"`
	DatacenterID types.String `tfsdk:"datacenter_id"`
	Name         types.String `tfsdk:"name"`
	Rule         types.String `tfsdk:"rule"`
	Strength     types.String `tfsdk:"strength"`
}

func newPlacementGroupResource() resource.Resource { return &placementGroupResource{} }

func (r *placementGroupResource) Metadata(_ context.Context, req resource.MetadataRequest, resp *resource.MetadataResponse) {
	resp.TypeName = req.ProviderTypeName + "_placement_group"
}

func (r *placementGroupResource) Schema(_ context.Context, _ resource.SchemaRequest, resp *resource.SchemaResponse) {
	resp.Schema = schema.Schema{
		Description: "VMs that stay on different servers, or on one. The datacenter needs at least three servers.",
		Attributes: map[string]schema.Attribute{
			"id":            idAttr(),
			"tenant_id":     fixed("Tenant ID."),
			"datacenter_id": fixed("Datacenter ID."),
			"name":          schema.StringAttribute{Required: true},
			"rule":          schema.StringAttribute{Required: true, Description: "APART or TOGETHER."},
			"strength": schema.StringAttribute{Optional: true, Computed: true, Default: stringdefault.StaticString("PREFERRED"),
				Description: "REQUIRED refuses a VM that cannot follow the rule. PREFERRED places it anyway."},
		},
	}
}

func (m *placementGroupModel) input() muxon.PlacementGroupInput {
	return muxon.PlacementGroupInput{Name: m.Name.ValueString(), Rule: m.Rule.ValueString(), Strength: m.Strength.ValueString()}
}

func (m *placementGroupModel) set(g *muxon.PlacementGroup) {
	m.ID, m.Name = types.StringValue(g.ID), types.StringValue(g.Name)
	m.Rule, m.Strength = types.StringValue(g.Rule), types.StringValue(g.Strength)
}

func (r *placementGroupResource) Create(ctx context.Context, req resource.CreateRequest, resp *resource.CreateResponse) {
	var m placementGroupModel
	resp.Diagnostics.Append(req.Plan.Get(ctx, &m)...)
	if resp.Diagnostics.HasError() {
		return
	}
	g, err := r.client.CreatePlacementGroup(ctx, m.TenantID.ValueString(), m.DatacenterID.ValueString(), m.input())
	if err != nil {
		resp.Diagnostics.AddError("Cannot create the placement group", err.Error())
		return
	}
	m.set(g)
	resp.Diagnostics.Append(resp.State.Set(ctx, &m)...)
}

func (r *placementGroupResource) Read(ctx context.Context, req resource.ReadRequest, resp *resource.ReadResponse) {
	var m placementGroupModel
	resp.Diagnostics.Append(req.State.Get(ctx, &m)...)
	if resp.Diagnostics.HasError() {
		return
	}
	g, err := r.client.GetPlacementGroup(ctx, m.TenantID.ValueString(), m.DatacenterID.ValueString(), m.ID.ValueString())
	if gone(ctx, err, resp, "placement group") {
		return
	}
	m.set(g)
	resp.Diagnostics.Append(resp.State.Set(ctx, &m)...)
}

func (r *placementGroupResource) Update(ctx context.Context, req resource.UpdateRequest, resp *resource.UpdateResponse) {
	var m placementGroupModel
	resp.Diagnostics.Append(req.Plan.Get(ctx, &m)...)
	if resp.Diagnostics.HasError() {
		return
	}
	g, err := r.client.UpdatePlacementGroup(ctx, m.TenantID.ValueString(), m.DatacenterID.ValueString(), m.ID.ValueString(), m.input())
	if err != nil {
		resp.Diagnostics.AddError("Cannot update the placement group", err.Error())
		return
	}
	m.set(g)
	resp.Diagnostics.Append(resp.State.Set(ctx, &m)...)
}

func (r *placementGroupResource) Delete(ctx context.Context, req resource.DeleteRequest, resp *resource.DeleteResponse) {
	var m placementGroupModel
	resp.Diagnostics.Append(req.State.Get(ctx, &m)...)
	if resp.Diagnostics.HasError() {
		return
	}
	deleted(&resp.Diagnostics,
		r.client.DeletePlacementGroup(ctx, m.TenantID.ValueString(), m.DatacenterID.ValueString(), m.ID.ValueString()), "placement group")
}

func (r *placementGroupResource) ImportState(ctx context.Context, req resource.ImportStateRequest, resp *resource.ImportStateResponse) {
	setImport(ctx, req, resp, "tenant_id", "datacenter_id", "id")
}
