/**
 * 前端共享错误码映射与人类可读错误文案模块（所有子页面共用，消除多页重复维护导致的键名漂移）。
 */
(function (global) {
    const t = (k, d) => (global.I18n && typeof global.I18n.t === 'function' ? global.I18n.t(k, d) : (d !== undefined ? d : k));
    const tf = (k, ...a) => (global.I18n && typeof global.I18n.tf === 'function' ? global.I18n.tf(k, ...a) : k);

    const ERROR_KEYS = Object.freeze({
        // 认证与通用
        'csrf.invalid': 'review.error.csrf',
        'item.not.found': 'review.error.item.not.found',
        'item.already.resolved': 'review.error.already.resolved',
        'item.not.rejected': 'review.error.item.not.rejected',
        'folder.already.pending': 'review.error.folder.already.pending',
        'unreject.log.failed': 'review.error.unreject.log.failed',
        'files.missing': 'review.error.files.missing',
        'candidate.not.found': 'review.error.candidate.not.found',
        'release.id.required': 'review.error.release.required',
        'candidates.expand.failed': 'review.error.expand.failed',
        // LLM 与联网识别
        'llm.judge.disabled': 'review.error.llm.disabled',
        'llm.not.configured': 'review.error.llm.not.configured',
        'llm.call.failed': 'review.error.llm.call.failed',
        'llm.web.search.unavailable': 'review.error.web.search.unavailable',
        'online.destination.exists': 'review.error.destination.exists',
        'online.duplicate.exists': 'review.duplicate.title',
        'online.track.credits.invalid': 'review.online.credits.invalid',
        'online.mbid.override.invalid': 'review.online.mbid.invalid',
        // 恢复与回收站
        'recovery.unavailable': 'review.error.recovery.unavailable',
        'recovery.already.running': 'review.error.online.already.running',
        'recovery.no.audio.files': 'review.error.no.audio.files',
        'recovery.item.not.found': 'recovery.error.item.not.found',
        'recovery.llm.partial.only': 'recovery.error.llm.partial.only',
        'recovery.directory.not.configured': 'recovery.error.directory.not.configured',
        'trash.restore.target.exists': 'recovery.error.restore.target.exists',
        'trash.manifest.missing': 'recovery.error.manifest.missing',
        'trash.manifest.invalid': 'recovery.error.manifest.invalid',
        'trash.entry.not.found': 'recovery.error.entry.not.found',
        'trash.id.invalid': 'recovery.error.id.invalid',
        // 本地标签归档
        'local.archive.stale': 'review.local.error.stale',
        'local.archive.metadata.required': 'review.local.error.required',
        'local.archive.tracks.invalid': 'review.local.error.tracks',
        'local.archive.write.failed': 'review.local.error.write',
        // 缺少封面工作流
        'cover.selection.expired': 'review.error.cover.expired',
        'cover.upload.empty': 'covers.err.upload.empty',
        'cover.upload.too.large': 'covers.err.upload.too.large',
        'cover.upload.invalid': 'covers.err.upload.invalid',
        'cover.url.required': 'covers.err.url.required',
        'cover.url.fetch.failed': 'covers.err.url.fetch.failed',
        'cover.selection.required': 'covers.err.selection.required',
        'cover.embed.partial.failed': 'covers.err.embed.partial.failed',
        'cover.apply.write.failed': 'covers.err.apply.write.failed',
        'cover.scan.already.running': 'covers.err.scan.already.running',
        'cover.search.unavailable': 'covers.err.search.unavailable',
        'search.queue.closed': 'covers.err.queue.closed',
        'unsafe.output.root': 'covers.err.unsafe.root',
        'missing.id': 'covers.err.missing.id',
        // 处理记录页
        'records.no.target': 'records.error.no.target',
        'operation.interrupted': 'records.error.interrupted',
        // 初始化引导
        'setup.required': 'setup.error.required',
        'setup.monitor.directory.missing': 'setup.error.monitor.missing',
        'setup.output.directory.missing': 'setup.error.output.missing',
        'setup.output.directory.unwritable': 'setup.error.output.unwritable',
        'setup.activation.failed': 'setup.error.activation.failed',
        'field.readonly': 'setup.error.readonly',
        'secret.required.on.endpoint.change': 'setup.error.secret.reentry',
        'api.key.required.on.url.change': 'setup.error.secret.reentry',
        'proxy.invalid': 'setup.s2.proxy.needHost',
        // MusicBrainz 回馈闭环
        'mb.contribution.not.found': 'contrib.err.not.found',
        'mb.contribution.cover.not.found': 'contrib.err.cover.not.found',
        'mb.contribution.release.invalid': 'contrib.err.release.invalid',
        'mb.contribution.release.not.found': 'contrib.err.release.not.found',
        'mb.contribution.release.empty.tracks': 'contrib.err.release.empty.tracks',
        'mb.contribution.local.files.missing': 'contrib.err.local.files.missing',
        'mb.contribution.track.mismatch': 'contrib.err.track.mismatch',
        'mb.contribution.backfill.write.failed': 'contrib.err.backfill.write.failed',
        'mb.contribution.backfill.record.failed': 'contrib.err.backfill.record.failed',
        'mb.contribution.persist.failed': 'contrib.err.persist.failed',
        'mb.contribution.draft.date.invalid': 'contrib.err.draft.date.invalid',
        'mb.contribution.draft.country.invalid': 'contrib.err.draft.country.invalid',
        'mb.contribution.review.not.online.confirmed': 'contrib.err.review.not.online',
        'mb.contribution.not.linked': 'contrib.err.not.linked',
        'mb.contribution.create.failed': 'contrib.err.create.failed',
        'mb.contribution.operation.failed': 'contrib.err.operation.failed',
        'musicbrainz.unavailable': 'contrib.err.mb.unavailable',
        'acoustid.client.key.missing': 'contrib.err.acoustid.client.missing',
        'acoustid.user.key.missing': 'contrib.err.acoustid.user.missing',
        'acoustid.unavailable': 'contrib.err.acoustid.unavailable',
        'acoustid.submit.no.valid.tracks': 'contrib.err.acoustid.no.tracks',
        'acoustid.submit.failed': 'contrib.err.acoustid.submit.failed',
        'acoustid.submit.already.running': 'contrib.err.acoustid.already.running',
        'acoustid.already.submitted': 'contrib.err.acoustid.already.submitted',
        'acoustid.submit.endpoint.invalid': 'contrib.err.acoustid.endpoint.invalid',
        'acoustid.submit.redirect.blocked': 'contrib.err.acoustid.redirect.blocked',
        'acoustid.error.invalid.client.key': 'contrib.err.acoustid.invalid.client',
        'acoustid.error.invalid.user.key': 'contrib.err.acoustid.invalid.user',
        'acoustid.error.rate.limited': 'contrib.err.acoustid.rate.limited',
        'acoustid.error.upstream': 'contrib.err.acoustid.upstream',
        'review.item.id.required': 'contrib.err.review.id.required',
        'review.queue.unavailable': 'contrib.err.review.unavailable',
        'online.candidate.not.found': 'contrib.err.online.candidate.missing',
        'invalid.status': 'contrib.err.invalid.status',
        'invalid.kind': 'contrib.err.invalid.kind',
        'invalid.request': 'contrib.err.invalid.request',
        // MusicBrainz 幕后人员补全与本地安全写回
        'mb.credits.release.missing': 'contrib.err.credits.release.missing',
        'mb.credits.enrich.unavailable': 'contrib.err.credits.enrich.unavailable',
        'mb.credits.local.files.missing': 'contrib.err.credits.local.files.missing',
        'mb.credits.nothing.to.write': 'contrib.err.credits.nothing.to.write',
        'mb.credits.write.failed': 'contrib.err.credits.write.failed',
        'mb.credits.rollback.partial': 'contrib.err.credits.rollback.partial',
        'mb.credits.duplicate.target': 'contrib.err.credits.duplicate.target',
        'mb.credits.sync.failed': 'contrib.err.credits.sync.failed',
        'mb.credits.tracks.unmatched': 'contrib.err.credits.tracks.unmatched',
        'mb.credits.relations.unavailable': 'contrib.err.credits.relations.unavailable',
        'mb.contribution.kind.unsupported': 'contrib.err.kind.unsupported',
        'mb.contribution.track.not.found': 'contrib.err.track.not.found',
        'mb.contribution.artist.mbid.invalid': 'contrib.err.artist.mbid.invalid',
        'mb.contribution.label.mbid.invalid': 'contrib.err.label.mbid.invalid',
        'mb.contribution.recording.mbid.invalid': 'contrib.err.recording.mbid.invalid',
        'tag.writer.unavailable': 'contrib.err.tag.writer.unavailable'
    });

    function humanError(code, overrides) {
        if (!code) return t('review.action.failed', 'Error');
        const msg = String(code);
        const coverage = /^online\.track\.coverage\.insufficient:(\d+)\/(\d+)$/.exec(msg);
        if (coverage) {
            return tf('review.error.online.coverage.insufficient', coverage[1], coverage[2]);
        }
        const mismatch = /^recovery\.workspace\.count\.mismatch:(\d+)\/(\d+)$/.exec(msg);
        if (mismatch) {
            return tf('recovery.workspace.count.mismatch', mismatch[1], mismatch[2]);
        }
        const key = (overrides && overrides[msg]) || ERROR_KEYS[msg];
        return key ? t(key, msg) : msg;
    }

    global.AppErrors = { ERROR_KEYS, humanError };
})(window);
