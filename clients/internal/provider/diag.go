package provider

import (
	"errors"
	"strings"

	"github.com/hashicorp/terraform-plugin-framework/diag"
)

// errorFrom joins the errors of diagnostics.
func errorFrom(d diag.Diagnostics) error {
	var parts []string
	for _, e := range d.Errors() {
		parts = append(parts, e.Summary()+": "+e.Detail())
	}
	return errors.New(strings.Join(parts, "; "))
}
