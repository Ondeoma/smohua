-- 通知先の送り先の URL を暗号化して持つ（受信 Webhook の URL はそれ自体が鍵. APP_SECRET の鍵. SecretBox の v2. 文脈は「form_target.url_enc:id」）.
-- 平文の列の値は DB からは暗号化できないので、起動のときにコードで移して平文の列を null にする（lib の SecretRewrap.Plain）.
-- 平文の列は、移し終えたことを確かめてから次の版で消す. secret_enc はもとから暗号文（起動のときに v2 に書き直す）.
alter table form_target add column url_enc text;
