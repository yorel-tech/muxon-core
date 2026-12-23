-- The console proxy checks the hypervisor certificate with the provider's TLS settings.
ALTER TABLE console_sessions
    ADD COLUMN provider_id UUID REFERENCES providers (id) ON DELETE CASCADE;
