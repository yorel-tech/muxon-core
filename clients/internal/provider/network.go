package provider

import (
	"context"
	"strings"

	"github.com/hashicorp/terraform-plugin-framework/resource"
	"github.com/hashicorp/terraform-plugin-framework/resource/schema"
	"github.com/hashicorp/terraform-plugin-framework/resource/schema/boolplanmodifier"
	"github.com/hashicorp/terraform-plugin-framework/resource/schema/int64planmodifier"
	"github.com/hashicorp/terraform-plugin-framework/resource/schema/listplanmodifier"
	"github.com/hashicorp/terraform-plugin-framework/resource/schema/planmodifier"
	"github.com/hashicorp/terraform-plugin-framework/types"

	"github.com/yorel-tech/muxon-core/clients/muxon"
)

// VPC

type vpcResource struct{ base }

type vpcModel struct {
	ID          types.String `tfsdk:"id"`
	TenantID    types.String `tfsdk:"tenant_id"`
	Name        types.String `tfsdk:"name"`
	CIDR        types.String `tfsdk:"cidr"`
	Description types.String `tfsdk:"description"`
}

func newVPCResource() resource.Resource { return &vpcResource{} }

func (r *vpcResource) Metadata(_ context.Context, req resource.MetadataRequest, resp *resource.MetadataResponse) {
	resp.TypeName = req.ProviderTypeName + "_vpc"
}

func (r *vpcResource) Schema(_ context.Context, _ resource.SchemaRequest, resp *resource.SchemaResponse) {
	resp.Schema = schema.Schema{
		Description: "A virtual private cloud of a tenant.",
		Attributes: map[string]schema.Attribute{
			"id":          idAttr(),
			"tenant_id":   fixed("Tenant ID."),
			"name":        schema.StringAttribute{Required: true},
			"cidr":        fixed("Private IPv4 range, such as 10.0.0.0/16."),
			"description": schema.StringAttribute{Optional: true},
		},
	}
}

func (m *vpcModel) set(v *muxon.VPC) {
	m.ID, m.Name, m.CIDR = types.StringValue(v.ID), types.StringValue(v.Name), types.StringValue(v.CIDR)
	m.Description = keep(m.Description, v.Description)
}

func (r *vpcResource) Create(ctx context.Context, req resource.CreateRequest, resp *resource.CreateResponse) {
	var m vpcModel
	resp.Diagnostics.Append(req.Plan.Get(ctx, &m)...)
	if resp.Diagnostics.HasError() {
		return
	}
	v, err := r.client.CreateVPC(ctx, m.TenantID.ValueString(), muxon.VPC{
		Name: m.Name.ValueString(), CIDR: m.CIDR.ValueString(), Description: m.Description.ValueString()})
	if err != nil {
		resp.Diagnostics.AddError("Cannot create the VPC", err.Error())
		return
	}
	m.set(v)
	resp.Diagnostics.Append(resp.State.Set(ctx, &m)...)
}

func (r *vpcResource) Read(ctx context.Context, req resource.ReadRequest, resp *resource.ReadResponse) {
	var m vpcModel
	resp.Diagnostics.Append(req.State.Get(ctx, &m)...)
	if resp.Diagnostics.HasError() {
		return
	}
	v, err := r.client.GetVPC(ctx, m.TenantID.ValueString(), m.ID.ValueString())
	if err == nil && muxon.Deleting(v.Status) {
		err = muxon.ErrNotFound
	}
	if gone(ctx, err, resp, "VPC") {
		return
	}
	m.set(v)
	resp.Diagnostics.Append(resp.State.Set(ctx, &m)...)
}

func (r *vpcResource) Update(ctx context.Context, req resource.UpdateRequest, resp *resource.UpdateResponse) {
	var m vpcModel
	resp.Diagnostics.Append(req.Plan.Get(ctx, &m)...)
	if resp.Diagnostics.HasError() {
		return
	}
	v, err := r.client.UpdateVPC(ctx, m.TenantID.ValueString(), m.ID.ValueString(), m.Name.ValueString(), m.Description.ValueString())
	if err != nil {
		resp.Diagnostics.AddError("Cannot update the VPC", err.Error())
		return
	}
	m.set(v)
	resp.Diagnostics.Append(resp.State.Set(ctx, &m)...)
}

func (r *vpcResource) Delete(ctx context.Context, req resource.DeleteRequest, resp *resource.DeleteResponse) {
	var m vpcModel
	resp.Diagnostics.Append(req.State.Get(ctx, &m)...)
	if resp.Diagnostics.HasError() {
		return
	}
	deleted(&resp.Diagnostics, r.client.DeleteVPC(ctx, m.TenantID.ValueString(), m.ID.ValueString()), "VPC")
}

func (r *vpcResource) ImportState(ctx context.Context, req resource.ImportStateRequest, resp *resource.ImportStateResponse) {
	setImport(ctx, req, resp, "tenant_id", "id")
}

// Subnet

type subnetResource struct{ base }

type subnetModel struct {
	ID               types.String `tfsdk:"id"`
	TenantID         types.String `tfsdk:"tenant_id"`
	VPCID            types.String `tfsdk:"vpc_id"`
	DatacenterID     types.String `tfsdk:"datacenter_id"`
	Name             types.String `tfsdk:"name"`
	CIDR             types.String `tfsdk:"cidr"`
	GatewayIP        types.String `tfsdk:"gateway_ip"`
	DNSServers       types.List   `tfsdk:"dns_servers"`
	Public           types.Bool   `tfsdk:"public"`
	AvailabilityZone types.String `tfsdk:"availability_zone"`
}

func newSubnetResource() resource.Resource { return &subnetResource{} }

func (r *subnetResource) Metadata(_ context.Context, req resource.MetadataRequest, resp *resource.MetadataResponse) {
	resp.TypeName = req.ProviderTypeName + "_subnet"
}

func (r *subnetResource) Schema(_ context.Context, _ resource.SchemaRequest, resp *resource.SchemaResponse) {
	resp.Schema = schema.Schema{
		Description: "A subnet of a VPC in one datacenter. Every change replaces it.",
		Attributes: map[string]schema.Attribute{
			"id":            idAttr(),
			"tenant_id":     fixed("Tenant ID."),
			"vpc_id":        fixed("VPC ID."),
			"datacenter_id": fixed("Datacenter ID."),
			"name":          fixed("Name."),
			"cidr":          fixed("IPv4 range inside the VPC."),
			"gateway_ip":    optionalFixed("Gateway address."),
			"dns_servers": schema.ListAttribute{Optional: true, ElementType: types.StringType,
				PlanModifiers: []planmodifier.List{listplanmodifier.RequiresReplace()}},
			"public": schema.BoolAttribute{Optional: true, Computed: true,
				PlanModifiers: []planmodifier.Bool{boolplanmodifier.UseStateForUnknown(), boolplanmodifier.RequiresReplaceIfConfigured()}},
			"availability_zone": optionalFixed("Availability zone."),
		},
	}
}

func (m *subnetModel) set(ctx context.Context, s *muxon.Subnet) error {
	m.ID, m.Name, m.CIDR = types.StringValue(s.ID), types.StringValue(s.Name), types.StringValue(s.CIDR)
	if s.DatacenterID != "" {
		m.DatacenterID = types.StringValue(s.DatacenterID)
	}
	m.GatewayIP, m.AvailabilityZone = keep(m.GatewayIP, s.GatewayIP), keep(m.AvailabilityZone, s.AvailabilityZone)
	m.Public = types.BoolValue(s.Public)
	if len(s.DNSServers) == 0 && (m.DNSServers.IsNull() || len(m.DNSServers.Elements()) > 0) {
		m.DNSServers = types.ListNull(types.StringType)
		return nil
	}
	v, d := types.ListValueFrom(ctx, types.StringType, s.DNSServers)
	if d.HasError() {
		return errorFrom(d)
	}
	m.DNSServers = v
	return nil
}

func (r *subnetResource) Create(ctx context.Context, req resource.CreateRequest, resp *resource.CreateResponse) {
	var m subnetModel
	resp.Diagnostics.Append(req.Plan.Get(ctx, &m)...)
	if resp.Diagnostics.HasError() {
		return
	}
	in := muxon.Subnet{
		Name: m.Name.ValueString(), CIDR: m.CIDR.ValueString(), DatacenterID: m.DatacenterID.ValueString(),
		GatewayIP: m.GatewayIP.ValueString(), Public: m.Public.ValueBool(), AvailabilityZone: m.AvailabilityZone.ValueString(),
	}
	if !m.DNSServers.IsNull() {
		resp.Diagnostics.Append(m.DNSServers.ElementsAs(ctx, &in.DNSServers, false)...)
		if resp.Diagnostics.HasError() {
			return
		}
	}
	s, err := r.client.CreateSubnet(ctx, m.TenantID.ValueString(), m.VPCID.ValueString(), in)
	if err == nil {
		err = m.set(ctx, s)
	}
	if err != nil {
		resp.Diagnostics.AddError("Cannot create the subnet", err.Error())
		return
	}
	resp.Diagnostics.Append(resp.State.Set(ctx, &m)...)
}

func (r *subnetResource) Read(ctx context.Context, req resource.ReadRequest, resp *resource.ReadResponse) {
	var m subnetModel
	resp.Diagnostics.Append(req.State.Get(ctx, &m)...)
	if resp.Diagnostics.HasError() {
		return
	}
	s, err := r.client.GetSubnet(ctx, m.TenantID.ValueString(), m.VPCID.ValueString(), m.ID.ValueString())
	if err == nil && muxon.Deleting(s.Status) {
		err = muxon.ErrNotFound
	}
	if gone(ctx, err, resp, "subnet") {
		return
	}
	if err := m.set(ctx, s); err != nil {
		resp.Diagnostics.AddError("Cannot read the subnet", err.Error())
		return
	}
	resp.Diagnostics.Append(resp.State.Set(ctx, &m)...)
}

// Update is never called: every attribute replaces the resource.
func (r *subnetResource) Update(context.Context, resource.UpdateRequest, *resource.UpdateResponse) {}

func (r *subnetResource) Delete(ctx context.Context, req resource.DeleteRequest, resp *resource.DeleteResponse) {
	var m subnetModel
	resp.Diagnostics.Append(req.State.Get(ctx, &m)...)
	if resp.Diagnostics.HasError() {
		return
	}
	deleted(&resp.Diagnostics, r.client.DeleteSubnet(ctx, m.TenantID.ValueString(), m.VPCID.ValueString(), m.ID.ValueString()), "subnet")
}

func (r *subnetResource) ImportState(ctx context.Context, req resource.ImportStateRequest, resp *resource.ImportStateResponse) {
	setImport(ctx, req, resp, "tenant_id", "vpc_id", "id")
}

// Security group

type sgResource struct{ base }

type sgModel struct {
	ID          types.String `tfsdk:"id"`
	TenantID    types.String `tfsdk:"tenant_id"`
	VPCID       types.String `tfsdk:"vpc_id"`
	Name        types.String `tfsdk:"name"`
	Description types.String `tfsdk:"description"`
}

func newSecurityGroupResource() resource.Resource { return &sgResource{} }

func (r *sgResource) Metadata(_ context.Context, req resource.MetadataRequest, resp *resource.MetadataResponse) {
	resp.TypeName = req.ProviderTypeName + "_security_group"
}

func (r *sgResource) Schema(_ context.Context, _ resource.SchemaRequest, resp *resource.SchemaResponse) {
	resp.Schema = schema.Schema{
		Description: "A security group of a VPC. Muxon adds a rule that allows all outgoing traffic.",
		Attributes: map[string]schema.Attribute{
			"id":          idAttr(),
			"tenant_id":   fixed("Tenant ID."),
			"vpc_id":      fixed("VPC ID."),
			"name":        fixed("Name."),
			"description": optionalFixed("Description."),
		},
	}
}

func (m *sgModel) set(v *muxon.SecurityGroup) {
	m.ID, m.Name = types.StringValue(v.ID), types.StringValue(v.Name)
	m.Description = keep(m.Description, v.Description)
}

func (r *sgResource) Create(ctx context.Context, req resource.CreateRequest, resp *resource.CreateResponse) {
	var m sgModel
	resp.Diagnostics.Append(req.Plan.Get(ctx, &m)...)
	if resp.Diagnostics.HasError() {
		return
	}
	v, err := r.client.CreateSecurityGroup(ctx, m.TenantID.ValueString(), m.VPCID.ValueString(), m.Name.ValueString(), m.Description.ValueString())
	if err != nil {
		resp.Diagnostics.AddError("Cannot create the security group", err.Error())
		return
	}
	m.set(v)
	resp.Diagnostics.Append(resp.State.Set(ctx, &m)...)
}

func (r *sgResource) Read(ctx context.Context, req resource.ReadRequest, resp *resource.ReadResponse) {
	var m sgModel
	resp.Diagnostics.Append(req.State.Get(ctx, &m)...)
	if resp.Diagnostics.HasError() {
		return
	}
	v, err := r.client.GetSecurityGroup(ctx, m.TenantID.ValueString(), m.VPCID.ValueString(), m.ID.ValueString())
	if gone(ctx, err, resp, "security group") {
		return
	}
	m.set(v)
	resp.Diagnostics.Append(resp.State.Set(ctx, &m)...)
}

// Update is never called: every attribute replaces the resource.
func (r *sgResource) Update(context.Context, resource.UpdateRequest, *resource.UpdateResponse) {}

func (r *sgResource) Delete(ctx context.Context, req resource.DeleteRequest, resp *resource.DeleteResponse) {
	var m sgModel
	resp.Diagnostics.Append(req.State.Get(ctx, &m)...)
	if resp.Diagnostics.HasError() {
		return
	}
	deleted(&resp.Diagnostics, r.client.DeleteSecurityGroup(ctx, m.TenantID.ValueString(), m.VPCID.ValueString(), m.ID.ValueString()), "security group")
}

func (r *sgResource) ImportState(ctx context.Context, req resource.ImportStateRequest, resp *resource.ImportStateResponse) {
	setImport(ctx, req, resp, "tenant_id", "vpc_id", "id")
}

// Security group rule

type ruleResource struct{ base }

type ruleModel struct {
	ID            types.String `tfsdk:"id"`
	TenantID      types.String `tfsdk:"tenant_id"`
	VPCID         types.String `tfsdk:"vpc_id"`
	GroupID       types.String `tfsdk:"security_group_id"`
	Direction     types.String `tfsdk:"direction"`
	Protocol      types.String `tfsdk:"protocol"`
	PortMin       types.Int64  `tfsdk:"port_range_min"`
	PortMax       types.Int64  `tfsdk:"port_range_max"`
	CIDR          types.String `tfsdk:"cidr"`
	SourceGroupID types.String `tfsdk:"source_security_group_id"`
}

func newSecurityGroupRuleResource() resource.Resource { return &ruleResource{} }

func (r *ruleResource) Metadata(_ context.Context, req resource.MetadataRequest, resp *resource.MetadataResponse) {
	resp.TypeName = req.ProviderTypeName + "_security_group_rule"
}

func (r *ruleResource) Schema(_ context.Context, _ resource.SchemaRequest, resp *resource.SchemaResponse) {
	port := schema.Int64Attribute{Optional: true,
		PlanModifiers: []planmodifier.Int64{int64planmodifier.RequiresReplace()}}
	resp.Schema = schema.Schema{
		Description: "A rule that allows traffic. Every change replaces it.",
		Attributes: map[string]schema.Attribute{
			"id":                       idAttr(),
			"tenant_id":                fixed("Tenant ID."),
			"vpc_id":                   fixed("VPC ID."),
			"security_group_id":        fixed("Security group ID."),
			"direction":                fixed("INGRESS or EGRESS."),
			"protocol":                 fixed("TCP, UDP, ICMP or ALL."),
			"port_range_min":           port,
			"port_range_max":           port,
			"cidr":                     optionalFixed("Peer addresses."),
			"source_security_group_id": optionalFixed("Peer security group, instead of cidr."),
		},
	}
}

func (m *ruleModel) set(v *muxon.SecurityGroupRule) {
	m.ID = types.StringValue(v.ID)
	// The server writes these in upper case. Keep the case of the configuration to avoid a change.
	if !strings.EqualFold(m.Direction.ValueString(), v.Direction) {
		m.Direction = types.StringValue(v.Direction)
	}
	if !strings.EqualFold(m.Protocol.ValueString(), v.Protocol) {
		m.Protocol = types.StringValue(v.Protocol)
	}
	m.PortMin, m.PortMax = types.Int64PointerValue(v.PortRangeMin), types.Int64PointerValue(v.PortRangeMax)
	m.CIDR, m.SourceGroupID = keep(m.CIDR, v.CIDR), keep(m.SourceGroupID, v.SourceSecurityGroupID)
}

func (r *ruleResource) Create(ctx context.Context, req resource.CreateRequest, resp *resource.CreateResponse) {
	var m ruleModel
	resp.Diagnostics.Append(req.Plan.Get(ctx, &m)...)
	if resp.Diagnostics.HasError() {
		return
	}
	v, err := r.client.CreateSecurityGroupRule(ctx, m.TenantID.ValueString(), m.VPCID.ValueString(), m.GroupID.ValueString(),
		muxon.SecurityGroupRule{
			Direction: strings.ToUpper(m.Direction.ValueString()), Protocol: strings.ToUpper(m.Protocol.ValueString()),
			PortRangeMin: m.PortMin.ValueInt64Pointer(), PortRangeMax: m.PortMax.ValueInt64Pointer(),
			CIDR: m.CIDR.ValueString(), SourceSecurityGroupID: m.SourceGroupID.ValueString(),
		})
	if err != nil {
		resp.Diagnostics.AddError("Cannot create the security group rule", err.Error())
		return
	}
	m.set(v)
	resp.Diagnostics.Append(resp.State.Set(ctx, &m)...)
}

func (r *ruleResource) Read(ctx context.Context, req resource.ReadRequest, resp *resource.ReadResponse) {
	var m ruleModel
	resp.Diagnostics.Append(req.State.Get(ctx, &m)...)
	if resp.Diagnostics.HasError() {
		return
	}
	v, err := r.client.GetSecurityGroupRule(ctx, m.TenantID.ValueString(), m.VPCID.ValueString(), m.GroupID.ValueString(), m.ID.ValueString())
	if gone(ctx, err, resp, "security group rule") {
		return
	}
	m.set(v)
	resp.Diagnostics.Append(resp.State.Set(ctx, &m)...)
}

// Update is never called: every attribute replaces the resource.
func (r *ruleResource) Update(context.Context, resource.UpdateRequest, *resource.UpdateResponse) {}

func (r *ruleResource) Delete(ctx context.Context, req resource.DeleteRequest, resp *resource.DeleteResponse) {
	var m ruleModel
	resp.Diagnostics.Append(req.State.Get(ctx, &m)...)
	if resp.Diagnostics.HasError() {
		return
	}
	err := r.client.DeleteSecurityGroupRule(ctx, m.TenantID.ValueString(), m.VPCID.ValueString(), m.GroupID.ValueString(), m.ID.ValueString())
	deleted(&resp.Diagnostics, err, "security group rule")
}

func (r *ruleResource) ImportState(ctx context.Context, req resource.ImportStateRequest, resp *resource.ImportStateResponse) {
	setImport(ctx, req, resp, "tenant_id", "vpc_id", "security_group_id", "id")
}

// Stack

type stackResource struct{ base }

type stackModel struct {
	ID           types.String `tfsdk:"id"`
	TenantID     types.String `tfsdk:"tenant_id"`
	DatacenterID types.String `tfsdk:"datacenter_id"`
	Name         types.String `tfsdk:"name"`
	Description  types.String `tfsdk:"description"`
}

func newStackResource() resource.Resource { return &stackResource{} }

func (r *stackResource) Metadata(_ context.Context, req resource.MetadataRequest, resp *resource.MetadataResponse) {
	resp.TypeName = req.ProviderTypeName + "_stack"
}

func (r *stackResource) Schema(_ context.Context, _ resource.SchemaRequest, resp *resource.SchemaResponse) {
	resp.Schema = schema.Schema{
		Description: "A stack groups the workloads of an application.",
		Attributes: map[string]schema.Attribute{
			"id":            idAttr(),
			"tenant_id":     fixed("Tenant ID."),
			"datacenter_id": fixed("Datacenter ID."),
			"name":          schema.StringAttribute{Required: true},
			"description":   schema.StringAttribute{Optional: true},
		},
	}
}

func (m *stackModel) set(v *muxon.Stack) {
	m.ID, m.Name = types.StringValue(v.ID), types.StringValue(v.Name)
	m.Description = keep(m.Description, v.Description)
}

func (r *stackResource) Create(ctx context.Context, req resource.CreateRequest, resp *resource.CreateResponse) {
	var m stackModel
	resp.Diagnostics.Append(req.Plan.Get(ctx, &m)...)
	if resp.Diagnostics.HasError() {
		return
	}
	v, err := r.client.CreateStack(ctx, m.TenantID.ValueString(), m.DatacenterID.ValueString(), m.Name.ValueString(), m.Description.ValueString())
	if err != nil {
		resp.Diagnostics.AddError("Cannot create the stack", err.Error())
		return
	}
	m.set(v)
	resp.Diagnostics.Append(resp.State.Set(ctx, &m)...)
}

func (r *stackResource) Read(ctx context.Context, req resource.ReadRequest, resp *resource.ReadResponse) {
	var m stackModel
	resp.Diagnostics.Append(req.State.Get(ctx, &m)...)
	if resp.Diagnostics.HasError() {
		return
	}
	v, err := r.client.GetStack(ctx, m.TenantID.ValueString(), m.DatacenterID.ValueString(), m.ID.ValueString())
	if err == nil && muxon.Deleting(v.Status) {
		err = muxon.ErrNotFound
	}
	if gone(ctx, err, resp, "stack") {
		return
	}
	m.set(v)
	resp.Diagnostics.Append(resp.State.Set(ctx, &m)...)
}

func (r *stackResource) Update(ctx context.Context, req resource.UpdateRequest, resp *resource.UpdateResponse) {
	var m stackModel
	resp.Diagnostics.Append(req.Plan.Get(ctx, &m)...)
	if resp.Diagnostics.HasError() {
		return
	}
	v, err := r.client.UpdateStack(ctx, m.TenantID.ValueString(), m.DatacenterID.ValueString(), m.ID.ValueString(),
		m.Name.ValueString(), m.Description.ValueString())
	if err != nil {
		resp.Diagnostics.AddError("Cannot update the stack", err.Error())
		return
	}
	m.set(v)
	resp.Diagnostics.Append(resp.State.Set(ctx, &m)...)
}

func (r *stackResource) Delete(ctx context.Context, req resource.DeleteRequest, resp *resource.DeleteResponse) {
	var m stackModel
	resp.Diagnostics.Append(req.State.Get(ctx, &m)...)
	if resp.Diagnostics.HasError() {
		return
	}
	deleted(&resp.Diagnostics, r.client.DeleteStack(ctx, m.TenantID.ValueString(), m.DatacenterID.ValueString(), m.ID.ValueString()), "stack")
}

func (r *stackResource) ImportState(ctx context.Context, req resource.ImportStateRequest, resp *resource.ImportStateResponse) {
	setImport(ctx, req, resp, "tenant_id", "datacenter_id", "id")
}
