-- USB devices, and adding and removing devices of existing VMs.

ALTER TABLE device_types
    ADD COLUMN kind TEXT NOT NULL DEFAULT 'PCI' CHECK (kind IN ('PCI', 'USB')),
    -- A USB mapping of Proxmox has one device per server, so a type can have several mappings.
    ADD COLUMN more_sources TEXT[] NOT NULL DEFAULT '{}';
COMMENT ON COLUMN device_types.source IS
    'A PCI resource mapping on Proxmox, or vendor:product on libvirt. For USB with "usb:" before it.';

ALTER TABLE vm_devices
    -- Which of the sources of its type a USB device is from, set with the choice of the node.
    ADD COLUMN source TEXT,
    ADD COLUMN state TEXT CHECK (state IN ('ADDING', 'REMOVING')),
    -- N of hostpciN or usbN on Proxmox. Null means the slot.
    ADD COLUMN device_number INTEGER;

ALTER TYPE job_type ADD VALUE IF NOT EXISTS 'VM_ADD_DEVICE';
ALTER TYPE job_type ADD VALUE IF NOT EXISTS 'VM_REMOVE_DEVICE';
