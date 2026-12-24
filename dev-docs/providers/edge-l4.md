# OSS L4 load balancing

Muxon OSS publishes TCP and UDP listeners with nftables on the edge appliance. The frontend address is the floating IP of an `INTERNET_FACING` load balancer. `INTERNAL` load balancers can be saved but stay `PENDING`, because Muxon does not assign private frontend addresses yet.

| Method | Path under `/api/v1/tenants/{tenantId}/vpcs/{vpcId}/load-balancers/{loadBalancerId}` |
|---|---|
| `GET`, `POST` | `/listeners`, `/targets` |
| `DELETE` | `/listeners/{listenerId}`, `/targets/{targetId}` |

A listener has a protocol, a port, and a target port. A target is a VM of the VPC or an address in one of its subnets, with a port and a weight from 1 to 1000. All listeners of a load balancer share its targets, and the port of the target is the one that is used.

Each new connection picks a target at random, in proportion to the weights:

```
iifname "muxonpub" ip daddr 203.0.113.20 tcp dport 80 \
  dnat ip to numgen random mod 3 map { 0 : 10.0.1.10 . 8080, 1-2 : 10.0.1.11 . 8080 }
```

Connection tracking keeps an existing connection on its target. Targets see the address of the client.

IPVS is not used. A test on Linux 6.8 showed that it does not forward into a VRF, and the VRFs are what keeps overlapping VPC networks apart.

A target is `HEALTHY` while its VM is running and has a known address. Other targets get no new connections. Muxon does not probe the port. Removing a target or a listener replaces the complete rule set in one step.

HTTP, HTTPS, and TLS-terminating listeners are rejected. `l7_lb_supported` stays false. Enterprise L7 load balancing is a separate product and is not configured by this agent.

A load balancer stays `PENDING` until it has a floating IP and at least one listener, and until the edge node has accepted it.
