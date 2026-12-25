// Package muxon is a client for the Muxon REST API. The CLI and the Terraform provider use it.
package muxon

import (
	"bytes"
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"
)

// Config says where the API is and how to sign in.
//
// Set either Token (an API token or an access token), or ClientID, ClientSecret and TokenURL of a
// service account at the identity provider.
type Config struct {
	Endpoint     string
	Token        string
	ClientID     string
	ClientSecret string
	TokenURL     string
	// CACertificate is a PEM bundle trusted in addition to the system roots.
	CACertificate      []byte
	InsecureSkipVerify bool
	UserAgent          string
}

// Client calls the Muxon API.
type Client struct {
	base *url.URL
	cfg  Config
	http *http.Client

	mu      sync.Mutex
	token   string
	expires time.Time

	// PollInterval is how often the Wait functions ask again.
	PollInterval time.Duration
}

// New checks the configuration and returns a client. It does not call the server.
func New(cfg Config) (*Client, error) {
	if cfg.Endpoint == "" {
		return nil, errors.New("the Muxon endpoint is not set")
	}
	base, err := url.Parse(strings.TrimRight(cfg.Endpoint, "/"))
	if err != nil || base.Host == "" || (base.Scheme != "http" && base.Scheme != "https") {
		return nil, fmt.Errorf("invalid endpoint %q: expected a URL such as https://muxon.example.com", cfg.Endpoint)
	}
	if !strings.HasSuffix(base.Path, "/api/v1") {
		base.Path += "/api/v1"
	}
	serviceAccount := cfg.ClientID != "" || cfg.ClientSecret != "" || cfg.TokenURL != ""
	switch {
	case cfg.Token == "" && !serviceAccount:
		return nil, errors.New("no credentials: set a token, or a client ID, client secret and token URL")
	case cfg.Token == "" && (cfg.ClientID == "" || cfg.ClientSecret == "" || cfg.TokenURL == ""):
		return nil, errors.New("a service account needs a client ID, a client secret and a token URL")
	}

	transport := http.DefaultTransport.(*http.Transport).Clone()
	tlsConfig := &tls.Config{MinVersion: tls.VersionTLS12, InsecureSkipVerify: cfg.InsecureSkipVerify} //nolint:gosec // opt-in
	if len(cfg.CACertificate) > 0 {
		pool, err := x509.SystemCertPool()
		if err != nil {
			pool = x509.NewCertPool()
		}
		if !pool.AppendCertsFromPEM(cfg.CACertificate) {
			return nil, errors.New("the CA certificate is not a PEM certificate")
		}
		tlsConfig.RootCAs = pool
	}
	transport.TLSClientConfig = tlsConfig

	return &Client{
		base: base,
		cfg:  cfg,
		http: &http.Client{
			Transport: transport,
			Timeout:   60 * time.Second,
			// A redirect could carry the credentials somewhere else.
			CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
		},
		PollInterval: 2 * time.Second,
	}, nil
}

// APIError is an answer of the API with a status other than 2xx.
type APIError struct {
	Method  string
	Path    string
	Status  int
	Code    string
	Message string
	Details map[string]any
}

func (e *APIError) Error() string {
	msg := e.Message
	if msg == "" {
		msg = http.StatusText(e.Status)
	}
	s := fmt.Sprintf("%s %s: %d", e.Method, e.Path, e.Status)
	if e.Code != "" {
		s += " " + e.Code
	}
	s += ": " + msg
	if len(e.Details) > 0 {
		if d, err := json.Marshal(e.Details); err == nil {
			s += " " + string(d)
		}
	}
	return s
}

// IsNotFound says whether err means that the object does not exist.
func IsNotFound(err error) bool {
	var apiErr *APIError
	if errors.As(err, &apiErr) {
		return apiErr.Status == http.StatusNotFound
	}
	return errors.Is(err, ErrNotFound)
}

// ErrNotFound is returned when an object is not in the list that would hold it.
var ErrNotFound = errors.New("not found")

func (c *Client) bearer(ctx context.Context) (string, error) {
	if c.cfg.Token != "" {
		return c.cfg.Token, nil
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.token != "" && time.Now().Before(c.expires) {
		return c.token, nil
	}
	form := url.Values{
		"grant_type":    {"client_credentials"},
		"client_id":     {c.cfg.ClientID},
		"client_secret": {c.cfg.ClientSecret},
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, c.cfg.TokenURL, strings.NewReader(form.Encode()))
	if err != nil {
		return "", fmt.Errorf("token request: %w", err)
	}
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	resp, err := c.http.Do(req)
	if err != nil {
		return "", fmt.Errorf("token request: %w", err)
	}
	defer resp.Body.Close()
	var out struct {
		AccessToken string `json:"access_token"`
		ExpiresIn   int    `json:"expires_in"`
		Error       string `json:"error"`
		Description string `json:"error_description"`
	}
	decodeErr := json.NewDecoder(io.LimitReader(resp.Body, 1<<20)).Decode(&out)
	if resp.StatusCode != http.StatusOK || out.AccessToken == "" {
		return "", fmt.Errorf("the identity provider refused the service account (%d %s %s)",
			resp.StatusCode, out.Error, out.Description)
	}
	if decodeErr != nil {
		return "", fmt.Errorf("token response: %w", decodeErr)
	}
	c.token = out.AccessToken
	// Renew a little early so that a request does not arrive with an expired token.
	c.expires = time.Now().Add(time.Duration(out.ExpiresIn)*time.Second - 30*time.Second)
	return c.token, nil
}

// Do calls the API. path starts after /api/v1. body and out may be nil.
func (c *Client) Do(ctx context.Context, method, path string, query url.Values, body, out any) error {
	var reader io.Reader
	if body != nil {
		data, err := json.Marshal(body)
		if err != nil {
			return fmt.Errorf("encode request: %w", err)
		}
		reader = bytes.NewReader(data)
	}
	target := c.base.String() + path
	if len(query) > 0 {
		target += "?" + query.Encode()
	}
	token, err := c.bearer(ctx)
	if err != nil {
		return err
	}
	req, err := http.NewRequestWithContext(ctx, method, target, reader)
	if err != nil {
		return err
	}
	req.Header.Set("Authorization", "Bearer "+token)
	req.Header.Set("Accept", "application/json")
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	if c.cfg.UserAgent != "" {
		req.Header.Set("User-Agent", c.cfg.UserAgent)
	}
	resp, err := c.http.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	data, err := io.ReadAll(io.LimitReader(resp.Body, 32<<20))
	if err != nil {
		return fmt.Errorf("%s %s: %w", method, path, err)
	}
	if resp.StatusCode < 200 || resp.StatusCode > 299 {
		apiErr := &APIError{Method: method, Path: path, Status: resp.StatusCode}
		var payload struct {
			Code    string         `json:"code"`
			Error   string         `json:"error"`
			Message string         `json:"message"`
			Details map[string]any `json:"details"`
		}
		if json.Unmarshal(data, &payload) == nil {
			apiErr.Code, apiErr.Message, apiErr.Details = payload.Code, payload.Message, payload.Details
			if apiErr.Message == "" {
				apiErr.Message = payload.Error
			}
		}
		return apiErr
	}
	if out == nil || len(bytes.TrimSpace(data)) == 0 {
		return nil
	}
	if err := json.Unmarshal(data, out); err != nil {
		return fmt.Errorf("%s %s: the answer is not the expected JSON: %w", method, path, err)
	}
	return nil
}

// list reads every page of a collection. Some collections answer with a plain array and some with
// an object that has items and total.
func list[T any](ctx context.Context, c *Client, path string, query url.Values, sizeParam string) ([]T, error) {
	var all []T
	for page := 1; ; page++ {
		q := url.Values{}
		for k, v := range query {
			q[k] = v
		}
		q.Set("page", fmt.Sprint(page))
		q.Set(sizeParam, "100")
		var raw json.RawMessage
		if err := c.Do(ctx, http.MethodGet, path, q, nil, &raw); err != nil {
			return nil, err
		}
		if trimmed := bytes.TrimSpace(raw); len(trimmed) > 0 && trimmed[0] == '[' {
			var items []T
			if err := json.Unmarshal(trimmed, &items); err != nil {
				return nil, fmt.Errorf("GET %s: %w", path, err)
			}
			return items, nil
		}
		var body struct {
			Items []T `json:"items"`
			Total int `json:"total"`
		}
		if err := json.Unmarshal(raw, &body); err != nil {
			return nil, fmt.Errorf("GET %s: %w", path, err)
		}
		all = append(all, body.Items...)
		if len(body.Items) == 0 || len(all) >= body.Total {
			return all, nil
		}
	}
}
