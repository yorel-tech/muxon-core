// Package cli is the muxon command line.
package cli

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"text/tabwriter"
	"time"

	"github.com/spf13/cobra"

	"github.com/yorel-tech/muxon-core/clients/muxon"
)

// Version is set at build time.
var Version = "dev"

// profile is what login saves.
type profile struct {
	Endpoint     string `json:"endpoint,omitempty"`
	Token        string `json:"token,omitempty"`
	ClientID     string `json:"clientId,omitempty"`
	ClientSecret string `json:"clientSecret,omitempty"`
	TokenURL     string `json:"tokenUrl,omitempty"`
	CAFile       string `json:"caFile,omitempty"`
	Insecure     bool   `json:"insecureSkipVerify,omitempty"`
	Tenant       string `json:"tenant,omitempty"`
}

type app struct {
	flags   profile
	output  string
	timeout time.Duration
	getenv  func(string) string
	in      io.Reader
}

func (a *app) configPath() (string, error) {
	if p := a.getenv("MUXON_CONFIG"); p != "" {
		return p, nil
	}
	dir, err := os.UserConfigDir()
	if err != nil {
		return "", err
	}
	return filepath.Join(dir, "muxon", "config.json"), nil
}

func (a *app) saved() (profile, error) {
	var p profile
	path, err := a.configPath()
	if err != nil {
		return p, err
	}
	data, err := os.ReadFile(path)
	if errors.Is(err, os.ErrNotExist) {
		return p, nil
	}
	if err != nil {
		return p, err
	}
	if err := json.Unmarshal(data, &p); err != nil {
		return p, fmt.Errorf("%s: %w", path, err)
	}
	return p, nil
}

func first(values ...string) string {
	for _, v := range values {
		if v != "" {
			return v
		}
	}
	return ""
}

// settings merges flags, then environment variables, then the saved login.
func (a *app) settings() (profile, error) {
	saved, err := a.saved()
	if err != nil {
		return profile{}, err
	}
	env := profile{
		Endpoint:     a.getenv("MUXON_ENDPOINT"),
		Token:        a.getenv("MUXON_TOKEN"),
		ClientID:     a.getenv("MUXON_CLIENT_ID"),
		ClientSecret: a.getenv("MUXON_CLIENT_SECRET"),
		TokenURL:     a.getenv("MUXON_TOKEN_URL"),
		CAFile:       a.getenv("MUXON_CA_FILE"),
		Insecure:     a.getenv("MUXON_INSECURE") == "true",
		Tenant:       a.getenv("MUXON_TENANT"),
	}
	f := a.flags
	out := profile{
		Endpoint: first(f.Endpoint, env.Endpoint, saved.Endpoint),
		CAFile:   first(f.CAFile, env.CAFile, saved.CAFile),
		Insecure: f.Insecure || env.Insecure || saved.Insecure,
		Tenant:   first(f.Tenant, env.Tenant, saved.Tenant),
	}
	// Credentials come from one source. A saved token must not reach an endpoint it was not saved for.
	for _, src := range []profile{f, env, saved} {
		if src.Token == "" && src.ClientID == "" && src.ClientSecret == "" && src.TokenURL == "" {
			continue
		}
		if src == saved && out.Endpoint != saved.Endpoint {
			break
		}
		out.Token, out.ClientID, out.ClientSecret, out.TokenURL = src.Token, src.ClientID, src.ClientSecret, src.TokenURL
		break
	}
	return out, nil
}

func clientFor(p profile) (*muxon.Client, error) {
	cfg := muxon.Config{
		Endpoint: p.Endpoint, Token: p.Token, ClientID: p.ClientID, ClientSecret: p.ClientSecret,
		TokenURL: p.TokenURL, InsecureSkipVerify: p.Insecure, UserAgent: "muxon-cli/" + Version,
	}
	if p.CAFile != "" {
		pem, err := os.ReadFile(p.CAFile)
		if err != nil {
			return nil, err
		}
		cfg.CACertificate = pem
	}
	return muxon.New(cfg)
}

// session is a signed-in command.
type session struct {
	*muxon.Client
	app      *app
	settings profile
}

func (a *app) session() (*session, error) {
	p, err := a.settings()
	if err != nil {
		return nil, err
	}
	c, err := clientFor(p)
	if err != nil {
		return nil, fmt.Errorf("%w (see 'muxon login --help')", err)
	}
	return &session{Client: c, app: a, settings: p}, nil
}

var uuidRe = regexp.MustCompile(`^[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}$`)

// resolve turns a name into an ID. An ID is returned as it is.
func resolve[T any](kind, ref string, list func() ([]T, error), key func(T) (id, name string)) (string, error) {
	if uuidRe.MatchString(ref) {
		return ref, nil
	}
	items, err := list()
	if err != nil {
		return "", fmt.Errorf("look up %s %q: %w", kind, ref, err)
	}
	var found []string
	for _, item := range items {
		if id, name := key(item); name == ref {
			found = append(found, id)
		}
	}
	switch len(found) {
	case 1:
		return found[0], nil
	case 0:
		return "", fmt.Errorf("no %s named %q", kind, ref)
	}
	return "", fmt.Errorf("%d %ss are named %q; use one of the IDs %s", len(found), kind, ref, strings.Join(found, ", "))
}

func (s *session) tenant(ctx context.Context) (string, error) {
	ref := s.settings.Tenant
	if ref == "" {
		return "", errors.New("name a tenant with --tenant or MUXON_TENANT")
	}
	return resolve("tenant", ref, func() ([]muxon.Tenant, error) {
		// A tenant role does not allow listing every tenant.
		mine, err := s.MyTenants(ctx)
		if err == nil {
			for _, t := range mine {
				if t.Name == ref {
					return mine, nil
				}
			}
		}
		return s.ListTenants(ctx)
	}, func(t muxon.Tenant) (string, string) { return t.ID, t.Name })
}

func (s *session) datacenter(ctx context.Context, tenantID, ref string) (string, error) {
	// The tenant's grants name its datacenters, and a tenant role may read them.
	return resolve("datacenter", ref, func() ([]muxon.Grant, error) { return s.ListGrants(ctx, tenantID) },
		func(g muxon.Grant) (string, string) { return g.Datacenter.ID, g.Datacenter.Name })
}

func (s *session) vpc(ctx context.Context, tenantID, ref string) (string, error) {
	return resolve("VPC", ref, func() ([]muxon.VPC, error) {
		all, err := s.ListVPCs(ctx, tenantID)
		live := all[:0]
		for _, v := range all {
			if !muxon.Deleting(v.Status) {
				live = append(live, v)
			}
		}
		return live, err
	}, func(v muxon.VPC) (string, string) { return v.ID, v.Name })
}

// print writes items as JSON or as a table.
func (s *session) print(cmd *cobra.Command, value any, header []string, rows [][]string) error {
	if s.app.output == "json" {
		enc := json.NewEncoder(cmd.OutOrStdout())
		enc.SetIndent("", "  ")
		return enc.Encode(value)
	}
	w := tabwriter.NewWriter(cmd.OutOrStdout(), 0, 4, 2, ' ', 0)
	fmt.Fprintln(w, strings.Join(header, "\t"))
	for _, r := range rows {
		fmt.Fprintln(w, strings.Join(r, "\t"))
	}
	return w.Flush()
}

func table[T any](s *session, cmd *cobra.Command, items []T, header []string, row func(T) []string) error {
	rows := make([][]string, 0, len(items))
	for _, item := range items {
		rows = append(rows, row(item))
	}
	if items == nil {
		items = []T{}
	}
	return s.print(cmd, items, header, rows)
}

// run builds a command that needs a signed-in session.
func (a *app) run(use, short string, args cobra.PositionalArgs,
	fn func(ctx context.Context, s *session, cmd *cobra.Command, args []string) error) *cobra.Command {
	return &cobra.Command{
		Use: use, Short: short, Args: args,
		RunE: func(cmd *cobra.Command, argv []string) error {
			s, err := a.session()
			if err != nil {
				return err
			}
			ctx, cancel := context.WithTimeout(cmd.Context(), a.timeout)
			defer cancel()
			return fn(ctx, s, cmd, argv)
		},
	}
}

func group(use, short string, children ...*cobra.Command) *cobra.Command {
	c := &cobra.Command{Use: use, Short: short, Args: cobra.NoArgs,
		RunE: func(cmd *cobra.Command, _ []string) error { return cmd.Help() }}
	c.AddCommand(children...)
	return c
}

// New returns the root command. getenv and in are parameters so that tests can set them.
func New(getenv func(string) string, in io.Reader) *cobra.Command {
	a := &app{getenv: getenv, in: in}
	root := group("muxon", "Manage a Muxon private cloud")
	root.Version = Version
	root.SilenceUsage = true
	root.SilenceErrors = true
	root.PersistentPreRunE = func(*cobra.Command, []string) error {
		if a.output != "table" && a.output != "json" {
			return fmt.Errorf("unknown output format %q: use table or json", a.output)
		}
		return nil
	}
	p := root.PersistentFlags()
	p.StringVar(&a.flags.Endpoint, "endpoint", "", "URL of Muxon (MUXON_ENDPOINT)")
	p.StringVar(&a.flags.Tenant, "tenant", "", "tenant name or ID (MUXON_TENANT)")
	p.StringVar(&a.flags.CAFile, "ca-file", "", "PEM file of the CA that signed the server certificate (MUXON_CA_FILE)")
	p.BoolVar(&a.flags.Insecure, "insecure-skip-verify", false, "do not check the server certificate")
	p.StringVarP(&a.output, "output", "o", "table", "output format: table or json")
	p.DurationVar(&a.timeout, "timeout", 30*time.Minute, "longest time a command may take")

	root.AddCommand(a.loginCmd(), a.logoutCmd(), a.tenantCmd(), a.datacenterCmd(), a.profileCmd(),
		a.vpcCmd(), a.subnetCmd(), a.securityGroupCmd(), a.stackCmd(), a.vmCmd(), a.jobCmd(),
		a.placementGroupCmd(), a.backupCmd(), a.approvalCmd(), a.apiCmd())
	return root
}
