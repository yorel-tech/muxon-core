// Package provider is the Muxon Terraform provider.
package provider

import (
	"context"
	"fmt"
	"os"
	"strings"
	"time"

	"github.com/hashicorp/terraform-plugin-framework/datasource"
	"github.com/hashicorp/terraform-plugin-framework/path"
	"github.com/hashicorp/terraform-plugin-framework/provider"
	"github.com/hashicorp/terraform-plugin-framework/provider/schema"
	"github.com/hashicorp/terraform-plugin-framework/resource"
	"github.com/hashicorp/terraform-plugin-framework/types"

	"github.com/yorel-tech/muxon-core/clients/muxon"
)

// Address is the source address of the provider.
const Address = "registry.terraform.io/yorel-tech/muxon"

type muxonProvider struct {
	version      string
	pollInterval time.Duration
}

// New returns the provider.
func New(version string) func() provider.Provider {
	return func() provider.Provider { return &muxonProvider{version: version} }
}

type providerModel struct {
	Endpoint     types.String `tfsdk:"endpoint"`
	Token        types.String `tfsdk:"token"`
	ClientID     types.String `tfsdk:"client_id"`
	ClientSecret types.String `tfsdk:"client_secret"`
	TokenURL     types.String `tfsdk:"token_url"`
	CAFile       types.String `tfsdk:"ca_file"`
	Insecure     types.Bool   `tfsdk:"insecure_skip_verify"`
}

func (p *muxonProvider) Metadata(_ context.Context, _ provider.MetadataRequest, resp *provider.MetadataResponse) {
	resp.TypeName = "muxon"
	resp.Version = p.version
}

func (p *muxonProvider) Schema(_ context.Context, _ provider.SchemaRequest, resp *provider.SchemaResponse) {
	optional := func(desc string) schema.StringAttribute {
		return schema.StringAttribute{Optional: true, Description: desc}
	}
	secret := func(desc string) schema.StringAttribute {
		return schema.StringAttribute{Optional: true, Sensitive: true, Description: desc}
	}
	resp.Schema = schema.Schema{
		Description: "Manage a Muxon private cloud.",
		Attributes: map[string]schema.Attribute{
			"endpoint":             optional("URL of Muxon. Environment: MUXON_ENDPOINT."),
			"token":                secret("API token. Environment: MUXON_TOKEN."),
			"client_id":            optional("Client ID of a service account. Environment: MUXON_CLIENT_ID."),
			"client_secret":        secret("Client secret of a service account. Environment: MUXON_CLIENT_SECRET."),
			"token_url":            optional("Token endpoint of the identity provider. Environment: MUXON_TOKEN_URL."),
			"ca_file":              optional("PEM file of the CA that signed the server certificate. Environment: MUXON_CA_FILE."),
			"insecure_skip_verify": schema.BoolAttribute{Optional: true, Description: "Do not check the server certificate."},
		},
	}
}

func (p *muxonProvider) Configure(ctx context.Context, req provider.ConfigureRequest, resp *provider.ConfigureResponse) {
	var m providerModel
	resp.Diagnostics.Append(req.Config.Get(ctx, &m)...)
	if resp.Diagnostics.HasError() {
		return
	}
	for name, v := range map[string]types.String{
		"endpoint": m.Endpoint, "token": m.Token, "client_id": m.ClientID,
		"client_secret": m.ClientSecret, "token_url": m.TokenURL, "ca_file": m.CAFile,
	} {
		if v.IsUnknown() {
			resp.Diagnostics.AddAttributeError(path.Root(name), "Unknown provider setting",
				"The provider cannot be set up with a value that is only known after apply.")
		}
	}
	if resp.Diagnostics.HasError() {
		return
	}
	value := func(v types.String, env string) string {
		if s := v.ValueString(); s != "" {
			return s
		}
		return os.Getenv(env)
	}
	cfg := muxon.Config{
		Endpoint:           value(m.Endpoint, "MUXON_ENDPOINT"),
		Token:              value(m.Token, "MUXON_TOKEN"),
		ClientID:           value(m.ClientID, "MUXON_CLIENT_ID"),
		ClientSecret:       value(m.ClientSecret, "MUXON_CLIENT_SECRET"),
		TokenURL:           value(m.TokenURL, "MUXON_TOKEN_URL"),
		InsecureSkipVerify: m.Insecure.ValueBool(),
		UserAgent:          "terraform-provider-muxon/" + p.version,
	}
	// Credentials written in the configuration win over a token from the environment.
	if m.Token.ValueString() == "" && (m.ClientID.ValueString() != "" || m.ClientSecret.ValueString() != "") {
		cfg.Token = ""
	}
	if file := value(m.CAFile, "MUXON_CA_FILE"); file != "" {
		pem, err := os.ReadFile(file)
		if err != nil {
			resp.Diagnostics.AddAttributeError(path.Root("ca_file"), "Cannot read the CA file", err.Error())
			return
		}
		cfg.CACertificate = pem
	}
	client, err := muxon.New(cfg)
	if err != nil {
		resp.Diagnostics.AddError("Cannot set up the Muxon client", err.Error())
		return
	}
	if p.pollInterval > 0 {
		client.PollInterval = p.pollInterval
	}
	resp.ResourceData = client
	resp.DataSourceData = client
}

func (p *muxonProvider) Resources(context.Context) []func() resource.Resource {
	return []func() resource.Resource{
		newTenantResource, newGrantResource, newVPCResource, newSubnetResource,
		newSecurityGroupResource, newSecurityGroupRuleResource, newStackResource, newVMResource,
		newPlacementGroupResource,
	}
}

func (p *muxonProvider) DataSources(context.Context) []func() datasource.DataSource {
	return []func() datasource.DataSource{
		newTenantDataSource, newDatacenterDataSource, newComputeProfileDataSource, newBackupPolicyDataSource,
	}
}

func clientFrom(data any) (*muxon.Client, error) {
	if data == nil {
		return nil, nil // Terraform has not configured the provider yet.
	}
	c, ok := data.(*muxon.Client)
	if !ok {
		return nil, fmt.Errorf("unexpected provider data %T", data)
	}
	return c, nil
}

// importID splits an import ID such as tenant_id/vpc_id/id.
func importID(id string, names ...string) ([]string, error) {
	parts := strings.Split(id, "/")
	if len(parts) == len(names) {
		ok := true
		for _, p := range parts {
			ok = ok && p != ""
		}
		if ok {
			return parts, nil
		}
	}
	return nil, fmt.Errorf("expected an ID of the form %s", strings.Join(names, "/"))
}
