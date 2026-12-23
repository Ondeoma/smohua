<script lang="scala">
import smohua.web.*
import smohua.web.parts.*
import smohua.shared.*

import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue

// フォームの共有（持ち主・編集できる人・回答を見るだけの人）の欄. フォームの設定と管理画面で使う.
// 値は渡された RV を直接変える（保存は呼ぶ側）. admin: 管理画面から（持ち主も変えられる. 自分を加えるボタンを出す）.
case class Props(owner: RV[Option[UserBrief]], editors: RV[List[UserBrief]], viewers: RV[List[UserBrief]], canEdit: Boolean, admin: Boolean = false)

case class State(userQ: RV[String] = RV(""), found: RV[List[UserBrief]] = RV(Nil), latest: LatestFn = useLatest())

def initState(p: Props) = State()

def search(s: State, p: Props): Unit = {
  val q = s.userQ.v.trim
  // 打つたびに探すので、届いた順が前後しても、最後の入力に対する結果だけを出す
  if (q.isEmpty) { s.latest.cancel(); s.found := Nil }
  else s.latest(Api.users(q, 8)).foreach(us =>
    s.found := us.filterNot(u => shared(p, u) || p.owner.v.exists(_.id == u.id)))
}

def shared(p: Props, u: UserBrief): Boolean = (p.editors.v ++ p.viewers.v).exists(_.id == u.id)

/** 共有に加える（edit なら編集できる人、そうでなければ回答を見るだけの人. 片方にだけ入れる）. */
def addMember(s: State, p: Props, u: UserBrief, edit: Boolean): Unit = {
  removeMember(p, u)
  if (edit) p.editors := p.editors.v :+ u else p.viewers := p.viewers.v :+ u
  s.found := Nil; s.userQ := ""
}
def removeMember(p: Props, u: UserBrief): Unit = {
  p.editors := p.editors.v.filterNot(_.id == u.id); p.viewers := p.viewers.v.filterNot(_.id == u.id)
}

/** 持ち主を変える（前の持ち主は、編集できる人として残す. 要らなければ外す）. */
def setOwner(s: State, p: Props, u: UserBrief): Unit = {
  val before = p.owner.v
  removeMember(p, u)
  p.owner := Some(u)
  before.filterNot(_.id == u.id).foreach(b => p.editors := p.editors.v :+ b)
  s.found := Nil; s.userQ := ""
}

def meMissing(p: Props) = computed {
  p.admin && Store.me.v.exists(m => !(p.owner.v.toList ++ p.editors.v ++ p.viewers.v).exists(_.id == m.id))
}
def addMe(s: State, p: Props): Unit = Store.me.v.foreach(m => addMember(s, p, UserBrief(m.id, m.name, m.avatarUrl), true))
</script>

<template>
  <div>
    <div v-for="o in props.owner.mapC(_.toList)" class="row person"><Avatar :user="Some(Fmt.person(o))" :size="24" /><span class="grow">{{ o.name }}</span><span class="badge">持ち主</span></div>
    <div v-for="u in props.editors" :key="u.id" class="row person">
      <Avatar :user="Some(Fmt.person(u))" :size="24" /><span class="grow">{{ u.name }}</span><span class="badge">{{ FormRole.label(FormRole.Editor) }}</span>
      <button v-if="props.canEdit" class="small ghost" @click="addMember(s, props, u, false)">見るだけにする</button>
      <button v-if="props.canEdit" class="small ghost" @click="removeMember(props, u)">外す</button>
    </div>
    <div v-for="u in props.viewers" :key="u.id" class="row person">
      <Avatar :user="Some(Fmt.person(u))" :size="24" /><span class="grow">{{ u.name }}</span><span class="badge">{{ FormRole.label(FormRole.Viewer) }}</span>
      <button v-if="props.canEdit" class="small ghost" @click="addMember(s, props, u, true)">編集できるようにする</button>
      <button v-if="props.canEdit" class="small ghost" @click="removeMember(props, u)">外す</button>
    </div>
    <div v-if="props.canEdit" class="add">
      <input type="search" v-model="s.userQ" placeholder="名前・メールで探して追加" @input="search(s, props)">
      <div v-if="s.found.mapC(_.nonEmpty)" class="found">
        <div v-for="u in s.found" :key="u.id" class="row">
          <Avatar :user="Some(Fmt.person(u))" :size="22" /><span class="grow">{{ u.name }}</span>
          <button v-if="props.admin" class="small ghost" @click="setOwner(s, props, u)">持ち主</button>
          <button class="small ghost" @click="addMember(s, props, u, true)">編集できる人</button>
          <button class="small ghost" @click="addMember(s, props, u, false)">見るだけ</button>
        </div>
      </div>
    </div>
    <button v-if="meMissing(props)" class="small me" @click="addMe(s, props)">＋ 自分を加える</button>
  </div>
</template>

<style scoped>
.person { padding: .3rem 0; }
.add { position: relative; margin-top: .5rem; max-width: 420px; }
.add input { width: 100%; }
.found { position: absolute; left: 0; right: 0; top: 2.3rem; background: var(--surface); border: 1px solid var(--line); border-radius: 8px; box-shadow: var(--shadow); z-index: 10; padding: .2rem; }
.found .row { padding: .35rem .5rem; border-radius: 6px; gap: .3rem; }
.found .row:hover { background: var(--hover); }
.me { margin-top: .5rem; }
</style>
