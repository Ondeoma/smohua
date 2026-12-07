#!/usr/bin/env bash
# 複数台の構成（scripts/ha-up.sh）の試験: ノードを止めながら、フォームの作成・公開・回答の送信・読み出しが続けられるか（流れは lib.sh の ha_check）
# 作成・公開・回答・読み出しは、ラウンドロビンでそれぞれ別のノードに当たる
set -euo pipefail
cd "$(dirname "$0")/.."
source scripts/lib.sh
PREFIX="HA 試験 $(date +%s)"
ha_create() {
  local id
  id=$(ha_api POST /api/forms "{\"title\":\"$PREFIX $1\",\"questions\":[{\"id\":\"name\",\"kind\":\"short\",\"label\":\"お名前\",\"required\":true}]}" | ha_json "d['id']")
  ha_api PATCH "/api/forms/$id" '{"status":"open"}' >/dev/null
  ha_api POST "/api/public/forms/$id/responses" "{\"answers\":{\"name\":\"$1\"}}" >/dev/null
  echo "$id"
}
# フォームと、送った回答（1 件）が読めれば成功
ha_read() {
  ha_api GET "/api/forms/$1" >/dev/null
  [ "$(ha_api GET "/api/forms/$1/responses" | ha_json "d['total']")" = 1 ]
}
ha_count() {
  ha_api GET "/api/forms?limit=500" | ha_json "len([f for f in d if f['title'].startswith('$PREFIX ') and f['responseCount'] == 1])"
}
ha_check
