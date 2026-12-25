terraform {
  required_providers {
    muxon = {
      source = "yorel-tech/muxon"
    }
  }
}

# The endpoint and credentials come from MUXON_ENDPOINT and MUXON_TOKEN.
provider "muxon" {}

variable "tenant" {
  type    = string
  default = "default"
}

variable "datacenter_id" {
  type        = string
  description = "A datacenter the tenant has a grant for."
}

data "muxon_tenant" "this" {
  name = var.tenant
}

resource "muxon_vpc" "app" {
  tenant_id = data.muxon_tenant.this.id
  name      = "app"
  cidr      = "10.0.0.0/16"
}

resource "muxon_subnet" "front" {
  tenant_id     = data.muxon_tenant.this.id
  vpc_id        = muxon_vpc.app.id
  datacenter_id = var.datacenter_id
  name          = "front"
  cidr          = "10.0.1.0/24"
}

resource "muxon_security_group" "web" {
  tenant_id = data.muxon_tenant.this.id
  vpc_id    = muxon_vpc.app.id
  name      = "web"
}

resource "muxon_security_group_rule" "https" {
  tenant_id         = data.muxon_tenant.this.id
  vpc_id            = muxon_vpc.app.id
  security_group_id = muxon_security_group.web.id
  direction         = "ingress"
  protocol          = "tcp"
  port_range_min    = 443
  port_range_max    = 443
  cidr              = "0.0.0.0/0"
}
