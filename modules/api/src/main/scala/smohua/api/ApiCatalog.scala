package smohua.api

/** REST API の一覧（MCP の list_api_endpoints と GET /api/endpoints）。 */
object ApiCatalog {
  final case class Endpoint(method: String, path: String, description: String)
  val all: List[Endpoint] = List(
    Endpoint("GET", "/api/me", "自分の情報"),
    Endpoint("GET", "/api/users?q=", "ユーザーを探す"),
    Endpoint(
      "GET",
      "/api/forms?q=",
      "自分が持ち主か、共有された（編集できる・回答を見るだけの）フォーム。role は自分の役割"
    ),
    Endpoint(
      "POST",
      "/api/forms",
      "フォームを作る {title, description?, questions?: [{id, kind, label, help?, required?, options?, scaleMin?, scaleMax?}]}。kind は short・long・single・multi・dropdown・scale・date・number・email"
    ),
    Endpoint("POST", "/api/forms/lookup", "フォームの題名・状態・回答の数をまとめて読む {ids}（連携サービス向け。100件まで）"),
    Endpoint("GET", "/api/forms/{formId}", "フォームの中身（質問・設定）。role は自分の役割（owner・editor・viewer＝回答を見るだけ）"),
    Endpoint(
      "PATCH",
      "/api/forms/{formId}",
      "フォームを変える {title?, description?, status?: draft|open|closed, access?: anyone|login, oneResponse?, confirmation?, questions?, notice?: {inApp, mail, stui, stuiChannel, statusEvents（受付の開始・締め切りも知らせる）, receipt（回答した人に控えをメールで送る）}, editorIds?（編集できる人）, viewerIds?（回答を見るだけの人. 共有は持ち主だけが変えられる）, schedule?: {from?, until?}（ISO 8601. 受付期間）, appearance?: {background, card, text, accent（#rrggbb）, submitLabel, showTitle, showDescription, showBranding, showAnonymous, css}}"
    ),
    Endpoint("DELETE", "/api/forms/{formId}", "フォームを削除する（持ち主）"),
    Endpoint("POST", "/api/forms/{formId}/duplicate", "フォームを写して新しい下書きを作る（編集できる人以上）"),
    Endpoint(
      "GET",
      "/api/forms/{formId}/responses?before=&limit=",
      "回答の一覧（新しい順。before は seq。total は最初のページだけ数え、続きのページでは -1）"
    ),
    Endpoint("GET", "/api/forms/{formId}/responses.csv", "回答の CSV"),
    Endpoint("DELETE", "/api/forms/{formId}/responses/{responseId}", "回答を削除する（編集できる人以上）"),
    Endpoint("GET", "/api/forms/{formId}/summary", "質問ごとの集計（選択肢の件数・平均・記述）"),
    Endpoint(
      "GET",
      "/api/forms/{formId}/targets",
      "フォームの通知先（受信 Webhook・Webhook・メールアドレス。持ち主。参照専用のキーには署名の鍵を返さず、URL はホストまで）"
    ),
    Endpoint(
      "POST",
      "/api/forms/{formId}/targets",
      "通知先を作る {name, kind: chat_hook|webhook|mail, url?, address?, events: [response.created|form.opened|form.closed], enabled}。webhook の署名の鍵 secret は、この応答でだけ返す"
    ),
    Endpoint("PUT", "/api/forms/{formId}/targets/{targetId}", "通知先を変える（種類は変えられない. 伏せた URL のままなら今の URL のまま）"),
    Endpoint("POST", "/api/forms/{formId}/targets/{targetId}/secret", "webhook の署名の鍵を作り直す（新しい鍵は、この応答でだけ返す）"),
    Endpoint("DELETE", "/api/forms/{formId}/targets/{targetId}", "通知先を削除する"),
    Endpoint("POST", "/api/forms/{formId}/targets/{targetId}/test", "通知先に試しの通知を送る（1人あたり1分に5回まで）"),
    Endpoint("GET", "/api/public/forms/{formId}", "回答する人に見せるフォーム"),
    Endpoint("POST", "/api/public/forms/{formId}/responses", "回答する {answers: {質問の id: 値}}（複数選ぶ質問は文字列の配列）"),
    Endpoint("GET", "/api/notifications?unread=true", "自分への通知"),
    Endpoint("POST", "/api/notifications/read", "通知を既読にする {ids?}（省略するとすべて）"),
    Endpoint("GET", "/api/integrations/links", "通知を送れる兄弟のサービス（stui）と、連携済みかどうか"),
    Endpoint("GET", "/api/integrations/stui/channels", "stui で投稿先に選べるチャンネル（自分が参加しているもの）"),
    Endpoint("GET", "/api/admin/forms?q=", "すべてのフォームの題名・持ち主・人数（管理者。共有されていないものも。質問・回答は返さない）"),
    Endpoint("DELETE", "/api/admin/forms/{formId}", "フォームを削除する（管理者）"),
    Endpoint("GET", "/api/admin/forms/{formId}/sharing", "フォームの持ち主と共有（管理者）"),
    Endpoint(
      "PUT",
      "/api/admin/forms/{formId}/sharing",
      "持ち主と共有を変える {ownerId, editorIds, viewerIds}（管理者の画面からだけ。API キー・トークンでは使えない）"
    ),
    Endpoint("GET", "/api/admin/users", "ユーザーの一覧（管理者）"),
    Endpoint("PATCH", "/api/admin/users/{userId}", "ユーザーを変える {isAdmin?, disabled?}（管理者）"),
    Endpoint("GET", "/api/admin/audit", "監査ログ（管理者）")
  )
}
