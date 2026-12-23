<script lang="scala">
import smohua.web.*
import smohua.web.parts.*
import smohua.shared.*
import io.circe.syntax.*

import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue

// 管理（システム管理者）: すべてのフォームの題名・持ち主・共有. 共有されていないものも扱える（質問・回答は出さない）.
case class State(forms: RV[List[AdminFormDto]] = RV(Nil), q: RV[String] = RV(""), hiddenOnly: RV[Boolean] = RV(false),
                 editing: RV[Option[AdminFormDto]] = RV(None), owner: RV[Option[UserBrief]] = RV(None),
                 editors: RV[List[UserBrief]] = RV(Nil), viewers: RV[List[UserBrief]] = RV(Nil), save: ActionState = useAction())

def initState() = State()

def load(s: State): Unit = Toasts.report(Api.get[List[AdminFormDto]]("/api/admin/forms" + Api.query("q" -> Some(s.q.v.trim))))(s.forms := _)

def mounted(s: State): Unit = load(s)

def open(s: State, f: AdminFormDto): Unit = Toasts.report(Api.get[FormSharingDto](s"/api/admin/forms/${f.id}/sharing")) { x =>
  s.owner := Some(x.owner); s.editors := x.editors; s.viewers := x.viewers; s.editing := Some(f)
}

def save(s: State, f: AdminFormDto): Unit = s.owner.v.foreach { o =>
  val r = FormSharingReq(o.id, s.editors.v.map(_.id), s.viewers.v.map(_.id))
  Toasts.report(s.save.run(Api.putUnit(s"/api/admin/forms/${f.id}/sharing", r.asJson))) { _ =>
    s.editing := None; load(s); Toasts.show("保存しました")
  }
}

def remove(s: State, f: AdminFormDto): Unit =
  Dialog.confirm(s"フォーム「${f.title}」と、集めた回答をすべて削除しますか？", "削除する") {
    Toasts.report(Api.delete(s"/api/admin/forms/${f.id}"))(_ => load(s))
  }

def shown(s: State) = computed { s.forms.v.filter(f => !s.hiddenOnly.v || !f.visible) }

def sharing(f: AdminFormDto): String =
  List(Option.when(f.editors > 0)(s"編集 ${f.editors}人"), Option.when(f.viewers > 0)(s"見るだけ ${f.viewers}人")).flatten.mkString("・")
</script>

<template>
  <div>
    <p class="muted small">共有されていないものも含めた、すべてのフォームです。質問と回答は、持ち主か共有された人にだけ見えます。
      中身を見る必要があるときは「共有」で自分を加えてください（変更は監査ログに残ります）。</p>
    <form class="row filter" @submit.prevent="load(s)">
      <input type="search" v-model="s.q" placeholder="題名・持ち主で絞り込み" class="grow"><button type="submit">検索</button>
      <label class="small"><input type="checkbox" v-model="s.hiddenOnly"> 自分に見えないものだけ</label>
    </form>
    <div class="table-wrap">
      <table class="list">
        <thead><tr><th>題名</th><th>持ち主</th><th>共有</th><th>回答</th><th>更新</th><th></th></tr></thead>
        <tbody>
          <tr v-for="f in shown(s)" :key="f.id">
            <td><a v-if="f.visible" :href="Paths.form(f.id)" @click.prevent="Router.go(Paths.form(f.id))">{{ f.title }}</a><span v-else>{{ f.title }}</span>
              <span :class='"badge st-" + f.status'>{{ FormStatus.label(f.status) }}</span><span v-if="!f.visible" class="badge">自分には見えない</span></td>
            <td class="small">{{ f.owner.name }}<span v-if="!f.ownerActive" class="badge">停止中</span></td>
            <td class="small">{{ sharing(f) }}</td>
            <td class="small">{{ f.responseCount }} 件</td>
            <td class="small nowrap">{{ Fmt.ago(f.updatedAt) }}</td>
            <td class="nowrap"><button class="small" @click="open(s, f)">共有</button> <button class="small danger" @click="remove(s, f)">削除</button></td>
          </tr>
        </tbody>
      </table>
    </div>
    <Modal v-for="f in s.editing.mapC(_.toList)" :key="f.id.toString" :onClose="_ => s.editing := None">
      <h2>「{{ f.title }}」の共有</h2>
      <p class="muted small">「名前・メールで探して追加」から、持ち主も変えられます。</p>
      <FormSharing :owner="s.owner" :editors="s.editors" :viewers="s.viewers" :canEdit="true" :admin="true" />
      <div class="actions"><button type="button" class="ghost" @click="s.editing := None">やめる</button>
        <button class="primary" :disabled="s.save.busy" @click="save(s, f)">保存</button></div>
    </Modal>
  </div>
</template>

<style scoped>
.filter { margin-bottom: .6rem; flex-wrap: wrap; }
</style>
