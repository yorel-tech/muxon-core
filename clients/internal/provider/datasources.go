package provider

import (
	"context"
	"fmt"

	"github.com/hashicorp/terraform-plugin-framework/datasource"
	"github.com/hashicorp/terraform-plugin-framework/datasource/schema"
	"github.com/hashicorp/terraform-plugin-framework/path"
	"github.com/hashicorp/terraform-plugin-framework/types"

	"github.com/yorel-tech/muxon-core/clients/muxon"
)

// lookup is a data source that finds an object by its name.
type lookup struct {
	client   *muxon.Client
	typeName string
	inTenant bool
	find     func(ctx context.Context, c *muxon.Client, tenantID, name string) ([]string, error)
}

func (d *lookup) Metadata(_ context.Context, req datasource.MetadataRequest, resp *datasource.MetadataResponse) {
	resp.TypeName = req.ProviderTypeName + "_" + d.typeName
}

func (d *lookup) Schema(_ context.Context, _ datasource.SchemaRequest, resp *datasource.SchemaResponse) {
	attrs := map[string]schema.Attribute{
		"id":   schema.StringAttribute{Computed: true},
		"name": schema.StringAttribute{Required: true},
	}
	if d.inTenant {
		attrs["tenant_id"] = schema.StringAttribute{Required: true}
	}
	resp.Schema = schema.Schema{Description: "Find a " + d.typeName + " by name.", Attributes: attrs}
}

func (d *lookup) Configure(_ context.Context, req datasource.ConfigureRequest, resp *datasource.ConfigureResponse) {
	c, err := clientFrom(req.ProviderData)
	if err != nil {
		resp.Diagnostics.AddError("Provider error", err.Error())
		return
	}
	d.client = c
}

func (d *lookup) Read(ctx context.Context, req datasource.ReadRequest, resp *datasource.ReadResponse) {
	var name, tenantID types.String
	resp.Diagnostics.Append(req.Config.GetAttribute(ctx, path.Root("name"), &name)...)
	if d.inTenant {
		resp.Diagnostics.Append(req.Config.GetAttribute(ctx, path.Root("tenant_id"), &tenantID)...)
	}
	if resp.Diagnostics.HasError() {
		return
	}
	ids, err := d.find(ctx, d.client, tenantID.ValueString(), name.ValueString())
	if err == nil && len(ids) != 1 {
		err = fmt.Errorf("found %d objects named %q, expected one", len(ids), name.ValueString())
	}
	if err != nil {
		resp.Diagnostics.AddError("Cannot find the "+d.typeName, err.Error())
		return
	}
	resp.Diagnostics.Append(resp.State.SetAttribute(ctx, path.Root("id"), ids[0])...)
	resp.Diagnostics.Append(resp.State.SetAttribute(ctx, path.Root("name"), name)...)
	if d.inTenant {
		resp.Diagnostics.Append(resp.State.SetAttribute(ctx, path.Root("tenant_id"), tenantID)...)
	}
}

func matching[T any](items []T, name string, key func(T) (string, string)) []string {
	var ids []string
	for _, item := range items {
		if id, n := key(item); n == name {
			ids = append(ids, id)
		}
	}
	return ids
}

func newTenantDataSource() datasource.DataSource {
	return &lookup{typeName: "tenant", find: func(ctx context.Context, c *muxon.Client, _, name string) ([]string, error) {
		key := func(t muxon.Tenant) (string, string) { return t.ID, t.Name }
		// Try the caller's own tenants first: a tenant role cannot list all of them.
		mine, err := c.MyTenants(ctx)
		if err != nil {
			return nil, err
		}
		if ids := matching(mine, name, key); len(ids) > 0 {
			return ids, nil
		}
		all, err := c.ListTenants(ctx)
		return matching(all, name, key), err
	}}
}

func newDatacenterDataSource() datasource.DataSource {
	return &lookup{typeName: "datacenter", find: func(ctx context.Context, c *muxon.Client, _, name string) ([]string, error) {
		all, err := c.ListDatacenters(ctx)
		return matching(all, name, func(d muxon.Datacenter) (string, string) { return d.ID, d.Name }), err
	}}
}

func newBackupPolicyDataSource() datasource.DataSource {
	return &lookup{typeName: "backup_policy", inTenant: true,
		find: func(ctx context.Context, c *muxon.Client, tenantID, name string) ([]string, error) {
			options, err := c.BackupOptions(ctx, tenantID)
			if err != nil {
				return nil, err
			}
			return matching(options.Policies, name, func(p muxon.BackupPolicy) (string, string) { return p.ID, p.Name }), nil
		}}
}

func newComputeProfileDataSource() datasource.DataSource {
	return &lookup{typeName: "compute_profile", inTenant: true,
		find: func(ctx context.Context, c *muxon.Client, tenantID, name string) ([]string, error) {
			all, err := c.ListComputeProfiles(ctx, tenantID)
			return matching(all, name, func(p muxon.ComputeProfile) (string, string) { return p.ID, p.Name }), err
		}}
}
