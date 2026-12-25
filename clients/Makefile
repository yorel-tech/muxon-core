VERSION ?= $(shell cat ../VERSION)
CLI_PKG := github.com/yorel-tech/muxon-core/clients/internal/cli

.PHONY: build test integration-test

build:
	CGO_ENABLED=0 go build -ldflags "-X $(CLI_PKG).Version=$(VERSION)" -o bin/muxon ./cmd/muxon
	CGO_ENABLED=0 go build -ldflags "-X main.version=$(VERSION)" -o bin/terraform-provider-muxon ./cmd/terraform-provider-muxon

test:
	go test ./...

# Needs a running Muxon Core; see README.md.
integration-test:
	TF_ACC=1 go test -tags=integration -count=1 ./test/
