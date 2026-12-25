package cli

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"

	"github.com/spf13/cobra"
)

func (a *app) loginCmd() *cobra.Command {
	var tokenStdin, secretStdin bool
	var clientID, tokenURL string
	cmd := &cobra.Command{
		Use:   "login",
		Short: "Check credentials and save them",
		Long: `Save how to sign in. Use an API token, created in the console:

  muxon login --endpoint https://muxon.example.com --token-stdin < token.txt

or a service account of the identity provider:

  muxon login --endpoint https://muxon.example.com --client-id ci \
    --token-url https://muxon.example.com/realms/muxon/protocol/openid-connect/token \
    --client-secret-stdin < secret.txt

Secrets are read from standard input or from MUXON_TOKEN and MUXON_CLIENT_SECRET, never from
arguments, which other users of the machine can see.`,
		Args: cobra.NoArgs,
		RunE: func(cmd *cobra.Command, _ []string) error {
			p := profile{
				Endpoint: first(a.flags.Endpoint, a.getenv("MUXON_ENDPOINT")),
				CAFile:   first(a.flags.CAFile, a.getenv("MUXON_CA_FILE")),
				Insecure: a.flags.Insecure,
				Tenant:   a.flags.Tenant,
				ClientID: first(clientID, a.getenv("MUXON_CLIENT_ID")),
				TokenURL: first(tokenURL, a.getenv("MUXON_TOKEN_URL")),
			}
			if tokenStdin && secretStdin {
				return errors.New("use only one of --token-stdin and --client-secret-stdin")
			}
			read := func() (string, error) {
				line, err := bufio.NewReader(a.in).ReadString('\n')
				if line = strings.TrimSpace(line); line == "" {
					return "", fmt.Errorf("nothing to read on standard input: %v", err)
				}
				return line, nil
			}
			var err error
			switch {
			case tokenStdin:
				p.Token, err = read()
			case p.ClientID != "":
				if secretStdin {
					p.ClientSecret, err = read()
				} else {
					p.ClientSecret = a.getenv("MUXON_CLIENT_SECRET")
				}
			default:
				p.Token = a.getenv("MUXON_TOKEN")
			}
			if err != nil {
				return err
			}
			if p.CAFile != "" {
				if p.CAFile, err = filepath.Abs(p.CAFile); err != nil {
					return err
				}
			}
			client, err := clientFor(p)
			if err != nil {
				return err
			}
			ctx, cancel := context.WithTimeout(cmd.Context(), a.timeout)
			defer cancel()
			tenants, err := client.MyTenants(ctx)
			if err != nil {
				return fmt.Errorf("sign-in failed: %w", err)
			}
			if err := a.save(p); err != nil {
				return err
			}
			names := make([]string, 0, len(tenants))
			for _, t := range tenants {
				names = append(names, t.Name)
			}
			fmt.Fprintf(cmd.OutOrStdout(), "Signed in to %s. Your tenants: %s\n", p.Endpoint,
				first(strings.Join(names, ", "), "none"))
			return nil
		},
	}
	cmd.Flags().BoolVar(&tokenStdin, "token-stdin", false, "read an API token from standard input")
	cmd.Flags().StringVar(&clientID, "client-id", "", "client ID of a service account")
	cmd.Flags().StringVar(&tokenURL, "token-url", "", "token endpoint of the identity provider")
	cmd.Flags().BoolVar(&secretStdin, "client-secret-stdin", false, "read the client secret from standard input")
	return cmd
}

// save writes the login so that only its owner can read it.
func (a *app) save(p profile) error {
	path, err := a.configPath()
	if err != nil {
		return err
	}
	if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
		return err
	}
	data, err := json.MarshalIndent(p, "", "  ")
	if err != nil {
		return err
	}
	// Write a new file and move it into place, so that an older file's permissions do not survive.
	tmp, err := os.CreateTemp(filepath.Dir(path), ".config-*")
	if err != nil {
		return err
	}
	defer os.Remove(tmp.Name())
	if _, err := tmp.Write(data); err != nil {
		tmp.Close()
		return err
	}
	if err := tmp.Close(); err != nil {
		return err
	}
	return os.Rename(tmp.Name(), path)
}

func (a *app) logoutCmd() *cobra.Command {
	return &cobra.Command{
		Use: "logout", Short: "Forget the saved login", Args: cobra.NoArgs,
		RunE: func(*cobra.Command, []string) error {
			path, err := a.configPath()
			if err != nil {
				return err
			}
			if err := os.Remove(path); err != nil && !errors.Is(err, os.ErrNotExist) {
				return err
			}
			return nil
		},
	}
}
