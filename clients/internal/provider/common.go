package provider

import (
	"context"

	"github.com/hashicorp/terraform-plugin-framework/diag"
	"github.com/hashicorp/terraform-plugin-framework/path"
	"github.com/hashicorp/terraform-plugin-framework/resource"
	"github.com/hashicorp/terraform-plugin-framework/resource/schema"
	"github.com/hashicorp/terraform-plugin-framework/resource/schema/planmodifier"
	"github.com/hashicorp/terraform-plugin-framework/resource/schema/stringplanmodifier"
	"github.com/hashicorp/terraform-plugin-framework/types"

	"github.com/yorel-tech/muxon-core/clients/muxon"
)

// base holds what every resource needs.
type base struct{ client *muxon.Client }

func (b *base) Configure(_ context.Context, req resource.ConfigureRequest, resp *resource.ConfigureResponse) {
	c, err := clientFrom(req.ProviderData)
	if err != nil {
		resp.Diagnostics.AddError("Provider error", err.Error())
		return
	}
	b.client = c
}

func idAttr() schema.StringAttribute {
	return schema.StringAttribute{Computed: true,
		PlanModifiers: []planmodifier.String{stringplanmodifier.UseStateForUnknown()}}
}

// fixed is a required value that cannot change on an existing object.
func fixed(desc string) schema.StringAttribute {
	return schema.StringAttribute{Required: true, Description: desc,
		PlanModifiers: []planmodifier.String{stringplanmodifier.RequiresReplace()}}
}

// optionalFixed is an optional value that cannot change on an existing object.
func optionalFixed(desc string) schema.StringAttribute {
	return schema.StringAttribute{Optional: true, Description: desc,
		PlanModifiers: []planmodifier.String{stringplanmodifier.RequiresReplace()}}
}

func computed(desc string) schema.StringAttribute {
	return schema.StringAttribute{Computed: true, Description: desc}
}

// optString keeps an unset value unset when the server answers with an empty string.
func optString(value string) types.String {
	if value == "" {
		return types.StringNull()
	}
	return types.StringValue(value)
}

// keep returns the server's value, and treats "" and unset as the same.
func keep(prior types.String, value string) types.String {
	if value == "" && !prior.IsNull() && !prior.IsUnknown() && prior.ValueString() == "" {
		return prior
	}
	return optString(value)
}

// gone removes a resource from the state when the server no longer has it.
func gone(ctx context.Context, err error, resp *resource.ReadResponse, what string) bool {
	if err == nil {
		return false
	}
	if muxon.IsNotFound(err) {
		resp.State.RemoveResource(ctx)
	} else {
		resp.Diagnostics.AddError("Cannot read the "+what, err.Error())
	}
	return true
}

// deleted reports a failed delete. An object that is already gone is not a failure.
func deleted(diags *diag.Diagnostics, err error, what string) {
	if err != nil && !muxon.IsNotFound(err) {
		diags.AddError("Cannot delete the "+what, err.Error())
	}
}

func setImport(ctx context.Context, req resource.ImportStateRequest, resp *resource.ImportStateResponse, names ...string) {
	parts, err := importID(req.ID, names...)
	if err != nil {
		resp.Diagnostics.AddError("Invalid import ID", err.Error())
		return
	}
	for i, name := range names {
		resp.Diagnostics.Append(resp.State.SetAttribute(ctx, path.Root(name), parts[i])...)
	}
}
