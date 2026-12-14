-- フォームの「回答を見るだけの人」（回答の一覧・集計・書き出しだけができる。質問・設定・共有は変えられず、回答も消せない）。
-- 編集できる人（form_editor）とは別の表に置く。両方に入っている人は、編集できる人として扱う。
-- 表を足すだけなので、古い版（この表を読まない）と同時に動いても、見るだけの人に見えないだけで、権限が広がることはない。
create table if not exists form_viewer (
  form_id uuid not null references form(id) on delete cascade,
  user_id uuid not null references app_user(id) on delete cascade,
  primary key (form_id, user_id)
);
create index if not exists form_viewer_user_idx on form_viewer (user_id);
