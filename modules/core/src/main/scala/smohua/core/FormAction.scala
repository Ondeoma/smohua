package smohua.core

import smohua.shared.FormRole

/**
 * フォームへの操作と、それに要る役割（フォームの権限の判定はここだけで行う）.
 *   - 回答を見るだけの人（viewer）: 見る（フォーム・回答の一覧・集計・CSV）だけ.
 *   - 編集できる人（editor）: 質問・設定・公開の範囲・見た目を変え、回答を消せる.
 *   - 持ち主と管理者（owner）: 共有（編集できる人・見るだけの人）・stui のチャンネル・通知先・フォームの削除.
 * min は要る役割、write は変更か（参照専用のキーでは断る）、denied は役割が足りないときのエラー.
 */
enum FormAction(val min: String, val write: Boolean, val denied: ErrorCode) {
  case View extends FormAction(FormRole.Viewer, false, ErrorCode.FormNotFound)
  case Edit extends FormAction(FormRole.Editor, true, ErrorCode.FormViewOnly)
  case DeleteResponse extends FormAction(FormRole.Editor, true, ErrorCode.FormViewOnly)
  case Share extends FormAction(FormRole.Owner, true, ErrorCode.FormEditorsOwnerOnly)
  case ChangeChannel extends FormAction(FormRole.Owner, true, ErrorCode.FormChannelOwnerOnly)
  case Delete extends FormAction(FormRole.Owner, true, ErrorCode.FormDeleteNotOwner)
  case ViewTargets extends FormAction(FormRole.Owner, false, ErrorCode.FormTargetOwnerOnly)
  case EditTargets extends FormAction(FormRole.Owner, true, ErrorCode.FormTargetOwnerOnly)

  /** その役割でできるか（参照専用のキーかどうかは見ない）. */
  def allows(role: String): Boolean = FormRole.atLeast(role, min)
}

object FormAction {

  /**
   * role（共有されていなければ None）・canWrite（変更できるキーか）で、操作 a をしてよいか.
   * 共有されていない人には、フォームがあることも見せない（FormNotFound）.
   */
  def check(role: Option[String], canWrite: Boolean, a: FormAction): Either[ErrorCode, Unit] = role match {
    case None => Left(ErrorCode.FormNotFound)
    case Some(_) if a.write && !canWrite => Left(ErrorCode.ApiKeyReadOnly)
    case Some(r) if !a.allows(r) => Left(a.denied)
    case _ => Right(())
  }
}
