-- Physical CPU sockets of each node. Enterprise licenses count them. NULL until the hypervisor has
-- been asked, which happens at the next usage refresh or inventory sync.

ALTER TABLE nodes ADD COLUMN cpu_sockets INTEGER NULL CHECK (cpu_sockets > 0);
