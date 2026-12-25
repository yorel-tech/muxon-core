# Public pools and upstream return routes

`muxonpub` is the name that the public uplink NIC must have on the appliance. Set the mode in the edge node record with `advertisementMode`, and the upstream router with `upstreamNextHop`.

Muxon advertises public addresses from an edge appliance in one of two ways. Both are operator-owned: Muxon does not configure the upstream router and does not write `/etc/network/interfaces`.

## ON_LINK

The public pool is in a subnet that is directly attached to the edge uplink `muxonpub`. Muxon installs each floating address as a `/32` on that interface. Neighbor discovery answers for those addresses. Use this when the home-lab switch or Proxmox bridge places the pool on the same L2 segment as the edge. Set `upstreamNextHop` here too, unless everything the VPCs need to reach is on that segment.

Set `upstreamOnLinkCidr` to the network of that segment, for example `192.168.0.0/24` in a home lab. The edge then answers machines on it directly:

```
ip route replace 192.168.0.0/24 dev muxonpub scope link table <vpc-table>
```

Without it, the answers go to the upstream router. The router did not see the request, so it usually drops them, and machines on the segment cannot connect to floating IPs or load balancers. Clients behind the router are not affected. A subnet or route of the VPC with an overlapping range wins, and the route is then left out.

## STATIC_ROUTE

The upstream router owns the pool and forwards it toward the edge. Muxon does not put the public addresses on-link. Default and public routes use the configured next hop:

```
ip route replace 0.0.0.0/0 via <upstream-next-hop> dev muxonpub onlink table <vpc-table>
```

`BGP` is an Enterprise advertisement mode and is rejected.

## Home-lab return route

The edge address is configured in the edge namespace. The router then has a static route for the tenant prefix via that address. With the edge at `192.168.1.20` and the router at `192.168.1.1`:

```bash
ip link add upstream type veth peer name edge
ip link set upstream up
ip link set edge netns <edge-namespace>
ip addr add 192.168.1.1/24 dev upstream
ip addr add 192.168.1.20/24 dev edge
ip route add 10.0.0.0/16 via 192.168.1.20 dev upstream
ip route get 10.0.0.5 from 192.168.1.1
```

The lookup prints `via 192.168.1.20`. Traffic toward `10.0.0.0/16` returns to the edge, which DNATs floating IPs and SNATs NAT-gateway traffic. Replace the dummy interfaces with the real upstream and edge NICs in a lab; keep the same route.

## What the edge will not change

The agent writes only `table inet muxon` and the VRF routes for the VPC generation. Operator bridges, SDN zones, and the upstream router stay outside that generation.
