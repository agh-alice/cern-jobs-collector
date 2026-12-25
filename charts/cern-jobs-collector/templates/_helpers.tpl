{{- /* The names as `helm create` makes them, https://helm.sh/docs/chart_template_guide/named_templates/ */}}
{{- define "cern-jobs-collector.fullname" -}}
{{- if .Values.fullnameOverride }}
{{- .Values.fullnameOverride | trunc 63 | trimSuffix "-" }}
{{- else }}
{{- $name := default .Chart.Name .Values.nameOverride }}
{{- if contains $name .Release.Name }}
{{- .Release.Name | trunc 63 | trimSuffix "-" }}
{{- else }}
{{- printf "%s-%s" .Release.Name $name | trunc 63 | trimSuffix "-" }}
{{- end }}
{{- end }}
{{- end }}

{{- /*
The name of one part's objects, which is also its label `app`, by which its Deployment finds its pods. That cannot be
changed on an object that exists, so every part has a fullnameOverride: whoever moves a running installation to this chart
keeps the names. 35 characters, because the name of a CronJob may have 52, and "-mlclient-restart" has 17.
  include "cern-jobs-collector.name" (list $ "mlclient")
*/}}
{{- define "cern-jobs-collector.name" -}}
{{- $root := index . 0 }}
{{- $part := index . 1 }}
{{- $v := $root.Values }}
{{- $values := index (dict "mlclient" $v.mlclient "mlclient-restart" $v.mlclient.restart "collector" $v.collector "fetcher" $v.fetcher "certificate-watch" $v.certificateWatch) $part }}
{{- $values.fullnameOverride | default (printf "%s-%s" (include "cern-jobs-collector.fullname" $root | trunc 35 | trimSuffix "-") $part) }}
{{- end }}

{{- /*
The recommended labels, https://helm.sh/docs/chart_best_practices/labels/. On the objects only: not in a selector, which
cannot be changed, and not on the pods, because helm.sh/chart would restart them with every new version of the chart.
  include "cern-jobs-collector.labels" (list $ "mlclient")
*/}}
{{- define "cern-jobs-collector.labels" -}}
{{- $root := index . 0 -}}
helm.sh/chart: {{ printf "%s-%s" $root.Chart.Name $root.Chart.Version | replace "+" "_" | trunc 63 | trimSuffix "-" }}
app.kubernetes.io/name: {{ default $root.Chart.Name $root.Values.nameOverride | trunc 63 | trimSuffix "-" }}
app.kubernetes.io/instance: {{ $root.Release.Name }}
app.kubernetes.io/version: {{ $root.Chart.AppVersion | quote }}
app.kubernetes.io/component: {{ index . 1 }}
app.kubernetes.io/managed-by: {{ $root.Release.Service }}
{{- end }}

{{- /*
An image as repository, repository:tag, repository@digest or repository:tag@digest. A digest without a tag stays alone.
  include "cern-jobs-collector.image" (dict "image" .Values.image "tag" .Chart.AppVersion)
*/}}
{{- define "cern-jobs-collector.image" -}}
{{- $tag := .image.tag | default (ternary "" .tag (not (empty .image.digest))) }}
{{- if not (or $tag .image.digest) }}
{{- fail (printf "the image %s has neither a tag nor a digest" .image.repository) }}
{{- end }}
{{- .image.repository }}{{ with $tag }}:{{ . }}{{ end }}{{ with .image.digest }}@{{ . }}{{ end }}
{{- end }}

{{- /* Host, port, user and database, checked: without them a pod would start and fail. */}}
{{- define "cern-jobs-collector.database.host" -}}
{{- required "database.host is not set: the PostgreSQL server that everything is written to" .Values.database.host }}
{{- end }}
{{- define "cern-jobs-collector.database.user" -}}
{{- required "database.user is not set: the owner of the tables" .Values.database.user }}
{{- end }}
{{- define "cern-jobs-collector.database.name" -}}
{{- required "database.name is not set" .Values.database.name }}
{{- end }}
{{- define "cern-jobs-collector.database.password" -}}
secretKeyRef:
  name: {{ required "database.existingSecret is not set: the Secret with the database password" .Values.database.existingSecret }}
  key: {{ .Values.database.keys.password }}
{{- end }}

{{- define "cern-jobs-collector.certificate.secret" -}}
{{- required "certificate.existingSecret is not set: the Secret with the Grid certificate, its key and its passphrase" .Values.certificate.existingSecret }}
{{- end }}

{{- /* The database, as psql wants to be told. */}}
{{- define "cern-jobs-collector.psqlEnv" -}}
- name: PGHOST
  value: {{ include "cern-jobs-collector.database.host" . | quote }}
- name: PGPORT
  value: {{ .Values.database.port | quote }}
- name: PGUSER
  value: {{ include "cern-jobs-collector.database.user" . | quote }}
- name: PGDATABASE
  value: {{ include "cern-jobs-collector.database.name" . | quote }}
- name: PGPASSWORD
  valueFrom:
    {{- include "cern-jobs-collector.database.password" . | nindent 4 }}
{{- end }}

{{- /* Where to read on: the runbook of an alert. */}}
{{- define "cern-jobs-collector.runbooks" -}}
https://github.com/agh-alice/cern-jobs-collector/blob/main/docs/operations
{{- end }}
