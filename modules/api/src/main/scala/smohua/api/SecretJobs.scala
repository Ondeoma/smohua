package smohua.api

import cats.effect.*
import doobie.Transactor
import sbirds.auth.SecretBox
import sbirds.db.JobLock
import sbirds.http.SecretRewrap

/**
 * 起動のときに裏で 1 回動かす、保存した秘密の値の整理（SecretRewrap. JobLock で 1 台だけ）:
 *  1. 通知先の平文の URL を url_enc に移し、平文の列を null にする（plains）
 *  2. 前の形式（v1）・前の鍵（APP_SECRET_PREVIOUS）の暗号文を、今の鍵の v2 に書き直す（columns と plains の暗号文の列）
 * 文脈は「表.暗号文の列:id」（TargetService と同じ. integration_token は lib の LinkClient のもの）.
 */
object SecretJobs {

  /** 暗号文の列（plains に入れた列のほか）. */
  val columns: List[SecretRewrap.Column] =
    List(SecretRewrap.IntegrationToken, SecretRewrap.Column("form_target", "secret_enc"))

  /** 前の版の平文の列. */
  val plains: List[SecretRewrap.Plain] = List(SecretRewrap.Plain("form_target", "url", "url_enc"))

  def run(xa: Transactor[IO], lock: JobLock, box: SecretBox): IO[Unit] =
    SecretRewrap.run(xa, lock, box)(columns, plains)
}
