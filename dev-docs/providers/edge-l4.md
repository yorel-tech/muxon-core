# OSS L4 load balancing

Muxon OSS publishes TCP and UDP listeners through IPVS on the edge appliance. The frontend address is the subnet VIP for an `INTERNAL` load balancer and the floating IP for an `INTERNET_FACING` load balancer. Targets use masquerade mode and weighted round-robin.

```bash
ipvsadm -A -t 203.0.113.20:80 -s wrr
ipvsadm -a -t 203.0.113.20:80 -r 10.0.1.10:8080 -m -w 1
ipvsadm -a -t 203.0.113.20:80 -r 10.0.1.11:8080 -m -w 2
ipvsadm -A -u 10.0.1.5:53 -s wrr
ipvsadm -a -u 10.0.1.5:53 -r 10.0.1.10:53 -m -w 1
```

A target with weight `0` is not installed, so new connections are not sent to it. Applying the same generation again adds nothing. Removing a target deletes that real server. Removing a listener deletes that virtual service. Muxon does not run `ipvsadm -C`, so virtual services it did not publish stay in place.

HTTP, HTTPS, and TLS-terminating listeners are rejected. `l7_lb_supported` stays false. Enterprise L7 load balancing is a separate product and is not configured by this agent.

A load balancer stays `PENDING` until it has a frontend address, a TCP or UDP listener, valid target addresses and ports, a non-negative weight, and room under the edge listener capacity. An internet-facing balancer without a floating IP stays pending.
