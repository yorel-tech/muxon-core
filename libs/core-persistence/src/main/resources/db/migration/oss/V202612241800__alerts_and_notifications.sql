-- Alerts about the platform, how to send them, and what is still to be sent.

CREATE TABLE alerts (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    -- What the alert is about; at most one open alert has a given key.
    alert_key TEXT NOT NULL,
    rule TEXT NOT NULL,
    severity TEXT NOT NULL CHECK (severity IN ('WARNING', 'CRITICAL')),
    resource_type TEXT NOT NULL,
    resource_id UUID NOT NULL,
    resource_name TEXT NOT NULL,
    message TEXT NOT NULL,
    opened_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    resolved_at TIMESTAMPTZ NULL,
    acknowledged_at TIMESTAMPTZ NULL,
    acknowledged_by TEXT NULL
);

CREATE UNIQUE INDEX ux_alerts_open_key ON alerts (alert_key) WHERE resolved_at IS NULL;
CREATE INDEX ix_alerts_opened ON alerts (opened_at DESC);

CREATE TABLE alert_notification_settings (
    id UUID PRIMARY KEY,
    email_enabled BOOLEAN NOT NULL DEFAULT FALSE,
    email_recipients TEXT NOT NULL DEFAULT '',
    webhook_enabled BOOLEAN NOT NULL DEFAULT FALSE,
    webhook_url TEXT NULL,
    webhook_secret TEXT NULL,
    minimum_severity TEXT NOT NULL DEFAULT 'WARNING' CHECK (minimum_severity IN ('WARNING', 'CRITICAL'))
);

CREATE TABLE alert_notifications (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    alert_id UUID NOT NULL REFERENCES alerts(id) ON DELETE CASCADE,
    event TEXT NOT NULL CHECK (event IN ('OPENED', 'ESCALATED', 'RESOLVED')),
    channel TEXT NOT NULL CHECK (channel IN ('EMAIL', 'WEBHOOK')),
    status TEXT NOT NULL CHECK (status IN ('PENDING', 'SENT', 'FAILED')),
    attempts INTEGER NOT NULL DEFAULT 0,
    last_error TEXT NULL,
    created_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX ix_alert_notifications_pending ON alert_notifications (created_at) WHERE status = 'PENDING';
CREATE INDEX ix_alert_notifications_alert ON alert_notifications (alert_id);
