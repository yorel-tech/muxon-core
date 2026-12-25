// Command muxon manages a Muxon private cloud.
package main

import (
	"context"
	"fmt"
	"os"
	"os/signal"

	"github.com/yorel-tech/muxon-core/clients/internal/cli"
)

func main() {
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt)
	defer stop()
	if err := cli.New(os.Getenv, os.Stdin).ExecuteContext(ctx); err != nil {
		fmt.Fprintln(os.Stderr, "Error:", err)
		os.Exit(1)
	}
}
