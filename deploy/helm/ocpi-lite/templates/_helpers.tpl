{{- define "ocpi-lite.name" -}}ocpi-lite{{- end -}}

{{- define "ocpi-lite.labels" -}}
app.kubernetes.io/name: {{ include "ocpi-lite.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
app.kubernetes.io/version: {{ .Chart.AppVersion | quote }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
helm.sh/chart: {{ .Chart.Name }}-{{ .Chart.Version }}
{{- end -}}

{{- define "ocpi-lite.selector" -}}
app.kubernetes.io/name: {{ include "ocpi-lite.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
{{- end -}}

{{- define "ocpi-lite.dbUrl" -}}
{{- if .Values.postgres.enabled -}}
jdbc:postgresql://{{ .Release.Name }}-postgres:5432/{{ .Values.postgres.database }}
{{- else -}}
{{ required "externalDatabase.url is required when postgres.enabled=false" .Values.externalDatabase.url }}
{{- end -}}
{{- end -}}
