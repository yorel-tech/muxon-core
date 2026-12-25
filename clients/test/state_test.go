//go:build integration

package test

import (
	"fmt"
	"strings"

	"github.com/hashicorp/terraform-plugin-testing/terraform"
)

type terraformState = terraform.State

// idFrom builds an import ID from attributes of a resource in the state.
func idFrom(s *terraformState, address string, keys ...string) (string, error) {
	r, ok := s.RootModule().Resources[address]
	if !ok {
		return "", fmt.Errorf("%s is not in the state", address)
	}
	parts := make([]string, len(keys))
	for i, k := range keys {
		parts[i] = r.Primary.Attributes[k]
	}
	return strings.Join(parts, "/"), nil
}
