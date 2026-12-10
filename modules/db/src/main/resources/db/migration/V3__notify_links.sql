-- 通知・送信待ちを、元のフォームと回答に結び付ける。
--  - 回答を削除したら、その回答の写し（画面内の通知・メールと stui の送信待ち・通知先への送信待ち）も一緒に消える。
--  - フォームを削除したら（削除から30日後に回答ごと消すとき）、送信待ちも一緒に消える。
--  - 回答の控えの通数を、フォームごとにも数えられる。

alter table notification add column response_id uuid references form_response(id) on delete cascade;
create index notification_response_idx on notification (response_id) where response_id is not null;

alter table notify_outbox add column form_id uuid references form(id) on delete cascade;
alter table notify_outbox add column response_id uuid references form_response(id) on delete cascade;
create index notify_outbox_response_idx on notify_outbox (response_id) where response_id is not null;
-- 同じフォームの回答の控え・同じ人への同じフォームの知らせを、時間で数える
create index notify_outbox_form_idx on notify_outbox (form_id, created_at) where form_id is not null;

-- 回答の控えの宛先ごとの回数は、大文字・小文字を区別せずに数える（lower(address) で引く）
drop index notify_outbox_address_idx;
create index notify_outbox_address_idx on notify_outbox (lower(address), created_at) where address is not null;

alter table form_delivery add column response_id uuid references form_response(id) on delete cascade;
create index form_delivery_response_idx on form_delivery (response_id) where response_id is not null;
