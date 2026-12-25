-- Deleting a VPC or stack used to leave its row as DELETING for good. The row kept the name in use,
-- counted against the tenant's VPC limit and blocked deleting the tenant. Deleting now removes the
-- row, so remove the rows that earlier versions left behind.
--
-- A VPC that got a subnet after it was deleted stays, because that subnet may still be in use.

DELETE FROM ipam_prefix_delegation d
USING stack s
WHERE d.stack_id = s.id
  AND s.status = 'DELETING';

DELETE FROM subnet_rbac r
USING stack s
WHERE r.principal_type = 'STACK'
  AND r.principal_id = s.id
  AND s.status = 'DELETING';

DELETE FROM stack WHERE status = 'DELETING';

UPDATE vpc SET status = 'ACTIVE'
WHERE status = 'DELETING'
  AND EXISTS (SELECT 1 FROM subnet WHERE subnet.vpc_id = vpc.id);

DELETE FROM vpc WHERE status = 'DELETING';
