{{- define "muxon-core.labels" -}}
app.kubernetes.io/name: {{ .name }}
app.kubernetes.io/part-of: muxon
app.kubernetes.io/instance: {{ .root.Release.Name }}
app.kubernetes.io/version: {{ .root.Chart.AppVersion | quote }}
app.kubernetes.io/managed-by: {{ .root.Release.Service }}
helm.sh/chart: {{ printf "%s-%s" .root.Chart.Name .root.Chart.Version | replace "+" "_" }}
app: {{ .name }}
{{- end }}

{{- define "muxon-core.image" -}}
{{ printf "%s/%s:%s" .root.Values.image.prefix .name (toString .root.Values.image.tag) }}
{{- end }}

{{- define "muxon-core.publicUrl" -}}
{{- $host := required "publicHost is required: the name or IP address that browsers use for Muxon" .Values.publicHost -}}
https://{{ $host }}{{ if ne (int .Values.httpsPort) 443 }}:{{ int .Values.httpsPort }}{{ end }}
{{- end }}

{{- define "muxon-core.issuerUri" -}}
{{- if .Values.bootstrap.initialConfig.issuerUri -}}
{{ .Values.bootstrap.initialConfig.issuerUri }}
{{- else if .Values.keycloak.enabled -}}
{{ include "muxon-core.publicUrl" . }}/realms/muxon-dev
{{- else -}}
{{ fail "bootstrap.initialConfig.issuerUri is required when keycloak.enabled is false" }}
{{- end -}}
{{- end }}

{{- define "muxon-core.backchannelIssuerUri" -}}
{{- if .Values.bootstrap.initialConfig.backchannelIssuerUri -}}
{{ .Values.bootstrap.initialConfig.backchannelIssuerUri }}
{{- else if and .Values.keycloak.enabled (not .Values.bootstrap.initialConfig.issuerUri) -}}
http://keycloak:8085/realms/muxon-dev
{{- end -}}
{{- end }}

{{- define "muxon-core.datasourceUrl" -}}
{{- if .Values.database.url -}}
{{ .Values.database.url }}
{{- else if .Values.postgres.enabled -}}
jdbc:postgresql://postgres:5432/muxon
{{- else -}}
{{ fail "database.url is required when postgres.enabled is false" }}
{{- end -}}
{{- end }}

{{- define "muxon-core.tenantAdmin" -}}
{{ .Values.bootstrap.initialConfig.tenantAdminUserName | default .Values.bootstrap.initialConfig.systemAdminUserName }}
{{- end }}

{{/* Muxon does not use the Kubernetes API, and needs none of the variables for its services. */}}
{{- define "muxon-core.podDefaults" -}}
automountServiceAccountToken: false
enableServiceLinks: false
{{- with .Values.podSysctls }}
securityContext:
  sysctls:
    {{- range $name, $value := . }}
    - { name: {{ $name }}, value: {{ $value | quote }} }
    {{- end }}
{{- end }}
{{- with .Values.image.pullSecrets }}
imagePullSecrets:
  {{- range . }}
  - name: {{ . }}
  {{- end }}
{{- end }}
{{- end }}

{{/* Replaces copies one at a time, each only after the new one is ready. */}}
{{- define "muxon-core.strategy" -}}
strategy:
  type: RollingUpdate
  rollingUpdate:
    maxUnavailable: 0
    maxSurge: 1
{{- end }}

{{/*
Copies of one service run on different servers, as long as there are enough servers. A server that is
lost does not count, so its copies start on the others after a minute.
*/}}
{{- define "muxon-core.placement" -}}
topologySpreadConstraints:
  - maxSkew: 1
    {{- with .root.Values.spreadOverServers }}
    # A copy that finds no server without another one waits until there is one.
    minDomains: {{ min . $.replicas }}
    {{- end }}
    topologyKey: kubernetes.io/hostname
    whenUnsatisfiable: DoNotSchedule
    nodeTaintsPolicy: Honor
    labelSelector:
      matchLabels:
        app: {{ .name }}
    matchLabelKeys: [pod-template-hash]
tolerations:
  - key: node.kubernetes.io/unreachable
    operator: Exists
    effect: NoExecute
    tolerationSeconds: 60
  - key: node.kubernetes.io/not-ready
    operator: Exists
    effect: NoExecute
    tolerationSeconds: 60
{{- end }}

{{/* Lets one server at a time be emptied, and never takes the last copy away. */}}
{{- define "muxon-core.disruptionBudget" -}}
{{- if gt (int .replicas) 1 }}
---
apiVersion: policy/v1
kind: PodDisruptionBudget
metadata:
  name: {{ .name }}
  labels:
    {{- include "muxon-core.labels" . | nindent 4 }}
spec:
  maxUnavailable: 1
  selector:
    matchLabels:
      app: {{ .name }}
{{- end }}
{{- end }}

{{/*
Writes the settings of the services into the pod. It waits until the job has migrated the database, so
a pod of a new version never runs on an old database.
*/}}
{{- define "muxon-core.settingsContainer" -}}
- name: settings
  image: {{ include "muxon-core.image" (dict "root" . "name" .Values.bootstrap.image) }}
  imagePullPolicy: {{ .Values.image.pullPolicy }}
  args:
    - --config-only
    - --wait-seconds
    - {{ .Values.bootstrapWaitSeconds | quote }}
    - --initial-config
    - /run/muxon/initial-config.yaml
    - --output-folder
    - /etc/muxon
    - --muxon-passphrase
    - /run/secrets/{{ .Values.bootstrap.secretKeys.passphrase }}
    - --muxon-db-password
    - /run/secrets/{{ .Values.bootstrap.secretKeys.dbPassword }}
  volumeMounts:
    - { name: initial-config, mountPath: /run/muxon, readOnly: true }
    - { name: service-config, mountPath: /etc/muxon }
    - { name: secrets, mountPath: /run/secrets, readOnly: true }
{{- end }}

{{- define "muxon-core.settingsVolumes" -}}
- name: initial-config
  configMap:
    name: muxon-initial-config
- name: service-config
  emptyDir:
    medium: Memory
- name: secrets
  secret:
    secretName: {{ .Values.bootstrap.existingSecret }}
{{- end }}

{{/* Only the passphrase: a service needs no other secret. */}}
{{- define "muxon-core.settingsMounts" -}}
- { name: service-config, mountPath: /etc/muxon, readOnly: true }
- name: secrets
  mountPath: /run/secrets/muxon-passphrase
  subPath: {{ .Values.bootstrap.secretKeys.passphrase }}
  readOnly: true
{{- end }}

{{- define "muxon-core.settingsChecksum" -}}
checksum/initial-config: {{ include (print .Template.BasePath "/initial-config.yaml") . | sha256sum }}
{{- end }}

{{/* The Java default is a quarter of the memory limit. */}}
{{- define "muxon-core.javaEnv" -}}
- name: JAVA_TOOL_OPTIONS
  value: "-XX:MaxRAMPercentage=60"
# Each copy reports its version and server. The Servers page shows them.
- name: MUXON_VERSION
  value: {{ .Values.image.tag | quote }}
- name: MUXON_SERVER
  valueFrom:
    fieldRef: { fieldPath: spec.nodeName }
{{- end }}
