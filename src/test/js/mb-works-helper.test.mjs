import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import vm from 'node:vm';

const SCRIPT_PATH = path.resolve('src/main/resources/static/mb-works-helper.user.js');
const SCRIPT_SOURCE = fs.readFileSync(SCRIPT_PATH, 'utf8');

function createMockTree() {
    return {
        empty: [],
        fromDistinctAscArray(arr) {
            return Array.isArray(arr) ? arr.slice() : [];
        },
        *iterate(t) {
            if (!t) return;
            for (const item of t) yield item;
        },
    };
}

function makeTargetTypeGroups(rels) {
    if (!rels || !rels.length) return [];
    return [['any', [{ phraseGroups: [{ relationships: rels }] }]]];
}

function createHarness({ releaseGid, tracks, existingWorksByRecId = {}, fetchImpl }) {
    let nextNegId = -1;
    const dispatches = [];
    const fetchCalls = [];
    const tree = createMockTree();

    const recStates = tracks.map((tr) => {
        const existing = existingWorksByRecId[tr.id] || [];
        const perfRels = existing.map((w) => ({
            id: nextNegId--,
            _status: w._removed ? 3 : 0,
            linkTypeID: 278,
            entity0: tr.recording,
            entity1: w.work,
        }));
        const workStates = existing.map((w) => ({
            isSelected: false,
            work: w.work,
            targetTypeGroups: makeTargetTypeGroups(w.artistRels || []),
        }));
        return {
            isSelected: false,
            recording: tr.recording,
            relatedWorks: workStates,
            targetTypeGroups: makeTargetTypeGroups(perfRels),
        };
    });

    const medium = {
        position: 1,
        tracks: tracks.map((tr, idx) => ({ position: tr.position || idx + 1, recording: tr.recording })),
    };

    const state = {
        entity: { entityType: 'release', gid: releaseGid, name: 'VAMPY', mediums: [medium] },
        mediums: [[medium, recStates]],
        selectedRecordings: new Set(),
        editNoteField: { value: '' },
    };

    function findRecState(recId) {
        return recStates.find((rs) => rs.recording.id === recId) || null;
    }

    function appendRel(targetGroups, rel) {
        if (!targetGroups.length) {
            targetGroups.push(['any', [{ phraseGroups: [{ relationships: [rel] }] }]]);
        } else {
            targetGroups[0][1][0].phraseGroups[0].relationships.push(rel);
        }
    }

    const linkedEntities = {
        artist: {},
        work: {},
        link_type: {
            168: { id: 168, type0: 'artist', type1: 'work', name: 'composer' },
            165: { id: 165, type0: 'artist', type1: 'work', name: 'lyricist' },
            297: { id: 297, type0: 'artist', type1: 'recording', name: 'arranger' },
            278: { id: 278, type0: 'recording', type1: 'work', name: 'performance' },
            226: { id: 226, gid: '39a08d0e-26e4-44fb-ae19-906f5fe9435d', type0: 'recording', type1: 'recording', name: 'karaoke' },
            'a3005666-a872-32c3-ad06-98af558e99b0': { id: 278, gid: 'a3005666-a872-32c3-ad06-98af558e99b0', type0: 'recording', type1: 'work', name: 'performance' },
            '39a08d0e-26e4-44fb-ae19-906f5fe9435d': { id: 226, gid: '39a08d0e-26e4-44fb-ae19-906f5fe9435d', type0: 'recording', type1: 'recording', name: 'karaoke' },
        },
        link_attribute_type: {
            1200: { id: 1200, gid: '3d984f6e-bbe2-4620-9425-5f32e945b60d', name: 'karaoke' },
            582: { id: 582, gid: 'c031ed4f-c9bb-4394-8cf5-e8ce4db512ae', name: 'instrumental' },
            578: { id: 578, gid: '70007db6-a8bc-46d7-a770-80e6a0bb551a', name: 'live' },
            579: { id: 579, gid: 'd2b63be6-91ec-426a-987a-30b47f8aae2d', name: 'partial' },
            '3d984f6e-bbe2-4620-9425-5f32e945b60d': { id: 1200, gid: '3d984f6e-bbe2-4620-9425-5f32e945b60d', name: 'karaoke' },
            'c031ed4f-c9bb-4394-8cf5-e8ce4db512ae': { id: 582, gid: 'c031ed4f-c9bb-4394-8cf5-e8ce4db512ae', name: 'instrumental' },
            '70007db6-a8bc-46d7-a770-80e6a0bb551a': { id: 578, gid: '70007db6-a8bc-46d7-a770-80e6a0bb551a', name: 'live' },
            'd2b63be6-91ec-426a-987a-30b47f8aae2d': { id: 579, gid: 'd2b63be6-91ec-426a-987a-30b47f8aae2d', name: 'partial' },
        },
        work_type: {
            17: { id: 17, name: 'Song' },
        },
        language: {
            198: { id: 198, iso_code_3: 'jpn', name: 'Japanese' },
        },
    };

    function dispatch(action) {
        dispatches.push(action);
        if (action.type === 'toggle-select-all-recordings') {
            if (!action.isSelected) state.selectedRecordings = new Set();
            else state.selectedRecordings = new Set(recStates.map((r) => r.recording));
            return;
        }
        if (action.type === 'toggle-select-recording') {
            const next = new Set(state.selectedRecordings);
            if (action.isSelected) next.add(action.recording);
            else next.delete(action.recording);
            state.selectedRecordings = next;
            return;
        }
        if (action.type === 'accept-batch-create-works-dialog') {
            for (const rec of state.selectedRecordings) {
                const rs = findRecState(rec.id);
                if (!rs) continue;
                const activeWorkCount = rs.relatedWorks.length;
                if (activeWorkCount > 0) continue;
                const newWork = {
                    entityType: 'work',
                    id: nextNegId--,
                    name: rec.name,
                    typeID: action.workType,
                    languages: (action.languages || []).map((l) => ({ language: l })),
                    _fromBatchCreateWorksDialog: true,
                };
                linkedEntities.work[newWork.id] = newWork;
                const perfRel = {
                    id: nextNegId--,
                    _status: 1,
                    linkTypeID: 278,
                    entity0: rec,
                    entity1: newWork,
                };
                appendRel(rs.targetTypeGroups, perfRel);
                rs.relatedWorks.push({
                    isSelected: false,
                    work: newWork,
                    targetTypeGroups: [],
                });
            }
            return;
        }
        if (action.type === 'load-work-relationships') {
            for (const rs of recStates) {
                for (const ws of rs.relatedWorks) {
                    if (ws.work.id === action.work.id) {
                        for (const rel of action.relationships) {
                            appendRel(ws.targetTypeGroups, {
                                id: rel.id || nextNegId--,
                                _status: 0,
                                linkTypeID: rel.linkTypeID,
                                entity0: rel.target,
                                entity1: ws.work,
                            });
                        }
                    }
                }
            }
            return;
        }
        if (action.type === 'update-relationship-state') {
            const rel = action.newRelationshipState;
            assert.ok(rel.entity0.entityType <= rel.entity1.entityType, 'entity0 <= entity1 invariant');
            if (rel.entity0.entityType === 'recording' && rel.entity1.entityType === 'work') {
                const rs = findRecState(rel.entity0.id);
                if (rs) {
                    appendRel(rs.targetTypeGroups, rel);
                    if (!rs.relatedWorks.some((w) => w.work.id === rel.entity1.id)) {
                        // Reuse same targetTypeGroups array across shared Work references
                        let sharedGroups = [];
                        for (const other of recStates) {
                            const found = other.relatedWorks.find((w) => w.work.id === rel.entity1.id);
                            if (found) {
                                sharedGroups = found.targetTypeGroups;
                                break;
                            }
                        }
                        rs.relatedWorks.push({ isSelected: false, work: rel.entity1, targetTypeGroups: sharedGroups });
                    }
                }
            } else if (rel.entity0.entityType === 'artist' && rel.entity1.entityType === 'work') {
                for (const rs of recStates) {
                    for (const ws of rs.relatedWorks) {
                        if (ws.work.id === rel.entity1.id) {
                            appendRel(ws.targetTypeGroups, rel);
                        }
                    }
                }
            } else if (rel.entity0.entityType === 'artist' && rel.entity1.entityType === 'recording') {
                const rs = findRecState(rel.entity1.id);
                if (rs) appendRel(rs.targetTypeGroups, rel);
            } else if (rel.entity0.entityType === 'recording' && rel.entity1.entityType === 'recording') {
                const rs0 = findRecState(rel.entity0.id);
                const rs1 = findRecState(rel.entity1.id);
                if (rs0) appendRel(rs0.targetTypeGroups, rel);
                if (rs1 && rs1 !== rs0) appendRel(rs1.targetTypeGroups, rel);
            }
            return;
        }
        if (action.type === 'update-edit-note') {
            state.editNoteField = { value: action.editNote };
        }
    }

    const sandbox = {
        __MAT_ENABLE_TEST_HOOKS__: true,
        URL,
        TextDecoder,
        atob: (s) => Buffer.from(s, 'base64').toString('binary'),
        setTimeout,
        clearTimeout,
        AbortController,
        fetch: async (url, opts) => {
            fetchCalls.push({ url, method: (opts && opts.method) || 'GET' });
            assert.equal((opts && opts.method) || 'GET', 'GET', 'userscript must NEVER send POST requests');
            return fetchImpl(url, opts);
        },
        MB: {
            constants: { RECORDING_OF_LINK_TYPE_GID: 'a3005666-a872-32c3-ad06-98af558e99b0' },
            tree,
            linkedEntities,
            relationshipEditor: {
                state,
                dispatch,
                getRelationshipStateId: () => nextNegId--,
            },
        },
        window: null,
        document: {
            getElementById: () => null,
            querySelector: () => null,
        },
    };
    sandbox.window = sandbox;
    sandbox.globalThis = sandbox;
    vm.runInNewContext(SCRIPT_SOURCE, sandbox);
    return {
        api: sandbox.__MAT_WORKS_HELPER_TEST__,
        state,
        dispatches,
        fetchCalls,
        linkedEntities,
    };
}

const REL_ID = '11111111-1111-4111-8111-111111111111';
const OTHER_REL_ID = '22222222-2222-4222-8222-222222222222';
const REC1_ID = 'aaaa1111-1111-4111-8111-111111111111';
const REC2_ID = 'aaaa2222-2222-4222-8222-222222222222';
const REC3_ID = 'aaaa3333-3333-4333-8333-333333333333';
const ART1_ID = 'bbbb1111-1111-4111-8111-111111111111';
const ART2_ID = 'bbbb2222-2222-4222-8222-222222222222';

test('rejects missing or mismatched releaseId with zero dispatches', async () => {
    const h = createHarness({
        releaseGid: REL_ID,
        tracks: [{ id: 101, recording: { entityType: 'recording', id: 101, gid: REC1_ID, name: 'VAMPY' } }],
        fetchImpl: async () => { throw new Error('should not fetch'); },
    });

    assert.throws(() => h.api.parsePayloadText(JSON.stringify({ v: 1, tracks: [] })), /releaseId/);
    assert.throws(() => h.api.parsePayloadText(JSON.stringify({ v: 1, releaseId: null, tracks: [] })), /releaseId/);

    const payload = h.api.parsePayloadText(JSON.stringify({
        v: 1,
        releaseId: OTHER_REL_ID,
        tracks: [{ discNo: 1, trackNo: 1, title: 'VAMPY', recordingId: REC1_ID, composers: [{ mbid: ART1_ID, name: 'A', needsVerification: false }] }],
    }));
    const plans = h.api.buildTrackPlans(payload);
    const snap = h.api.snapshotPlansForRun(payload, plans, true);
    await assert.rejects(() => h.api.applySnapshotToEditor(snap, () => {}), /不一致/);
    assert.equal(h.dispatches.length, 0);
    assert.equal(h.fetchCalls.length, 0);
});

test('does not fall back to track position when recordingId mismatches and never misclassifies (Midnight)', () => {
    const h = createHarness({
        releaseGid: REL_ID,
        tracks: [{ id: 101, recording: { entityType: 'recording', id: 101, gid: REC1_ID, name: 'Midnight' } }],
        fetchImpl: async () => { throw new Error('unused'); },
    });

    assert.equal(h.api.stripVersionSuffix('Song (Midnight)'), null);
    assert.equal(h.api.stripVersionSuffix('VAMPY (Latin Night Version)'), 'VAMPY');

    const payload = h.api.parsePayloadText(JSON.stringify({
        v: 1,
        releaseId: REL_ID,
        tracks: [{
            discNo: 1,
            trackNo: 1,
            title: 'Other',
            recordingId: REC2_ID, // does not match REC1_ID on track 1!
            composers: [{ mbid: ART1_ID, name: 'Artist 1' }], // omitted needsVerification -> default true
        }],
    }));
    const plans = h.api.buildTrackPlans(payload);
    assert.equal(plans[0].matched, null, 'must NOT fall back to track position when recordingId mismatches');
    assert.equal(plans[0].recordingIdMismatch, true);
    assert.equal(plans[0].credits[0].needsVerification, true, 'missing needsVerification must default to true');
    assert.equal(plans[0].credits[0].selected, false);
});

test('creates base Work when only REUSE track has checked composer, handles 429 Retry-After, and batches per-track lyricsLanguage', async () => {
    let art1Attempts = 0;
    const h = createHarness({
        releaseGid: REL_ID,
        tracks: [
            { id: 101, position: 1, recording: { entityType: 'recording', id: 101, gid: REC1_ID, name: 'VAMPY' } },
            { id: 102, position: 2, recording: { entityType: 'recording', id: 102, gid: REC2_ID, name: 'VAMPY (Latin Night Version)' } },
            { id: 103, position: 3, recording: { entityType: 'recording', id: 103, gid: REC3_ID, name: 'きみキミ血ぅ毒' } },
        ],
        fetchImpl: async (url) => {
            if (url.includes(ART1_ID)) {
                art1Attempts++;
                if (art1Attempts === 1) {
                    return { ok: false, status: 429, headers: new Map([['Retry-After', '0']]) };
                }
                return {
                    ok: true,
                    status: 200,
                    json: async () => ({ entityType: 'artist', id: 5001, gid: ART1_ID, name: 'カワイヒデヒロ' }),
                };
            }
            if (url.includes(ART2_ID)) {
                return {
                    ok: true,
                    status: 200,
                    json: async () => ({ entityType: 'artist', id: 5002, gid: ART2_ID, name: 'tepe' }),
                };
            }
            throw new Error('unexpected url: ' + url);
        },
    });

    const payload = h.api.parsePayloadText(JSON.stringify({
        v: 1,
        releaseId: REL_ID,
        albumTitle: 'VAMPY',
        tracks: [
            {
                discNo: 1,
                trackNo: 1,
                title: 'VAMPY',
                recordingId: REC1_ID,
                lyricsLanguage: null, // instrumental or unknown
                composers: [{ mbid: ART1_ID, name: 'カワイヒデヒロ', needsVerification: true }],
            },
            {
                discNo: 1,
                trackNo: 2,
                title: 'VAMPY (Latin Night Version)',
                recordingId: REC2_ID,
                composers: [{ mbid: ART1_ID, name: 'カワイヒデヒロ', needsVerification: true }],
            },
            {
                discNo: 1,
                trackNo: 3,
                title: 'きみキミ血ぅ毒',
                recordingId: REC3_ID,
                lyricsLanguage: 'jpn',
                composers: [{ mbid: ART2_ID, name: 'tepe', needsVerification: false }],
                arrangers: [{ mbid: ART2_ID, name: 'tepe', needsVerification: false }],
                evidenceUrls: ['https://prtimes.jp/main/html/rd/p/000000700.000044525.html'],
            },
        ],
    }));

    const plans = h.api.buildTrackPlans(payload);
    assert.equal(plans[0].workMode, 'CREATE');
    assert.equal(plans[1].workMode, 'REUSE:0');
    // Uncheck base track 1, manually check composer ONLY on reuse track 2!
    plans[0].credits[0].selected = false;
    plans[1].credits[0].selected = true;

    const snap = h.api.snapshotPlansForRun(payload, plans, true);
    const res = await h.api.applySnapshotToEditor(snap, () => {});

    assert.equal(art1Attempts, 2, '429 response should trigger retry');
    assert.ok(h.linkedEntities.artist[5001], 'artist must be registered in live linkedEntities.artist');
    assert.equal(res.createdWorkCount, 2, 'both VAMPY (for reuse track) and track 3 should create Works');
    assert.equal(res.linkedReuseCount, 1, 'Latin Night Version should link to VAMPY Work');
    assert.equal(res.addedRelCount, 3, 'composer on shared VAMPY + composer & arranger on track 3');

    // Verify per-track lyricsLanguage batching: track 1 has [] languages, track 3 has [jpn]
    const batchCreateActions = h.dispatches.filter((d) => d.type === 'accept-batch-create-works-dialog');
    assert.equal(batchCreateActions.length, 2, 'tracks with distinct lyricsLanguage must batch separately');
    const langCounts = batchCreateActions.map((a) => a.languages.length).sort();
    assert.deepEqual(langCounts, [0, 1]);
    assert.ok(h.state.editNoteField.value.includes('https://prtimes.jp/main/html/rd/p/000000700.000044525.html'));
});

test('peels non-parenthesized and stacked suffixes, guards false positives, and classifies attributes', () => {
    const h = createHarness({
        releaseGid: REL_ID,
        tracks: [],
        fetchImpl: async () => { throw new Error('unused'); },
    });

    const a1 = h.api.analyzeTrackVersion('キセキ色 -instrumental-');
    assert.equal(a1.strippedBase, 'キセキ色');
    assert.equal(a1.suggestedPerformanceAttr, 'karaoke');

    const a2 = h.api.analyzeTrackVersion('Resistance! -off-vocal-');
    assert.equal(a2.strippedBase, 'Resistance!');
    assert.equal(a2.suggestedPerformanceAttr, 'karaoke');

    const a3 = h.api.analyzeTrackVersion('ユメミテル ～instrumental～');
    assert.equal(a3.strippedBase, 'ユメミテル');
    assert.equal(a3.suggestedPerformanceAttr, 'karaoke');

    const a4 = h.api.analyzeTrackVersion('花れ話れ 【オリジナル・カラオケ】');
    assert.equal(a4.strippedBase, '花れ話れ');
    assert.equal(a4.suggestedPerformanceAttr, 'karaoke');

    const a5 = h.api.analyzeTrackVersion('キセキ色 (TV Size) -instrumental-');
    assert.equal(a5.strippedBase, 'キセキ色');
    assert.deepEqual(Array.from(a5.intermediateBases), ['キセキ色 (TV Size)', 'キセキ色']);
    assert.equal(a5.suggestedPerformanceAttr, 'karaoke');

    const a6 = h.api.analyzeTrackVersion('キセキ色 (Piano Ver.)');
    assert.equal(a6.strippedBase, 'キセキ色');
    assert.equal(a6.suggestedPerformanceAttr, 'instrumental');

    const a7 = h.api.analyzeTrackVersion('キセキ色 (TV Size)');
    assert.equal(a7.strippedBase, 'キセキ色');
    assert.equal(a7.suggestedPerformanceAttr, 'partial');

    assert.equal(h.api.stripVersionSuffix('Song (Midnight)'), null);
    assert.equal(h.api.stripVersionSuffix('Rock - Roll'), null);
});

test('reuses vocal Work with karaoke attribute and karaoke recording link without creating duplicate Work, and deduplicates on rerun', async () => {
    const h = createHarness({
        releaseGid: REL_ID,
        tracks: [
            { id: 101, position: 1, recording: { entityType: 'recording', id: 101, gid: REC1_ID, name: 'キセキ色' } },
            { id: 102, position: 2, recording: { entityType: 'recording', id: 102, gid: REC2_ID, name: 'キセキ色 -instrumental-' } },
            { id: 103, position: 3, recording: { entityType: 'recording', id: 103, gid: REC3_ID, name: '未收录原曲 -instrumental-' } },
        ],
        fetchImpl: async (url) => {
            if (url.includes(ART1_ID)) {
                return {
                    ok: true,
                    status: 200,
                    json: async () => ({ entityType: 'artist', id: 5001, gid: ART1_ID, name: 'Naozumi Mabuchi' }),
                };
            }
            throw new Error('unexpected url: ' + url);
        },
    });

    const payload = h.api.parsePayloadText(JSON.stringify({
        v: 1,
        releaseId: REL_ID,
        albumTitle: 'Kiseki',
        tracks: [
            {
                discNo: 1,
                trackNo: 1,
                title: 'キセキ色',
                recordingId: REC1_ID,
                lyricsLanguage: 'jpn',
                composers: [{ mbid: ART1_ID, name: 'Naozumi Mabuchi', needsVerification: false }],
                arrangers: [{ mbid: ART1_ID, name: 'Naozumi Mabuchi', needsVerification: false }],
            },
            {
                discNo: 1,
                trackNo: 2,
                title: 'キセキ色 -instrumental-',
                recordingId: REC2_ID,
                composers: [{ mbid: ART1_ID, name: 'Naozumi Mabuchi', needsVerification: false }],
                arrangers: [{ mbid: ART1_ID, name: 'Naozumi Mabuchi', needsVerification: false }],
            },
            {
                discNo: 1,
                trackNo: 3,
                title: '未收录原曲 -instrumental-',
                recordingId: REC3_ID,
                composers: [{ mbid: ART1_ID, name: 'Naozumi Mabuchi', needsVerification: false }],
                arrangers: [{ mbid: ART1_ID, name: 'Naozumi Mabuchi', needsVerification: false }],
            },
        ],
    }));

    const plans = h.api.buildTrackPlans(payload);
    assert.equal(plans[0].workMode, 'CREATE');
    assert.equal(plans[1].workMode, 'REUSE:0');
    assert.equal(plans[1].performanceAttr, 'karaoke');
    assert.equal(plans[1].linkKaraokeRecording, true);
    assert.equal(plans[1].karaokeSourceRec.id, 101);
    assert.equal(plans[1].credits.find((c) => c.role === 'composer').selected, false);
    assert.equal(plans[1].credits.find((c) => c.role === 'arranger').selected, true);

    // Standalone instrumental must default to SKIP and must NOT auto-create suffixed Work
    assert.equal(plans[2].standaloneInstrumental, true);
    assert.equal(plans[2].workMode, 'SKIP');
    assert.equal(plans[2].credits.find((c) => c.role === 'composer').selected, false);
    assert.equal(plans[2].credits.find((c) => c.role === 'arranger').selected, true);

    const snap = h.api.snapshotPlansForRun(payload, plans, true);
    const res = await h.api.applySnapshotToEditor(snap, () => {});

    assert.equal(res.createdWorkCount, 1, 'only vocal track creates a Work');
    assert.equal(res.linkedReuseCount, 1, 'instrumental track links to vocal Work');
    assert.equal(res.linkedKaraokeRecCount, 1, 'karaoke recording links to vocal recording');
    assert.equal(res.addedRelCount, 4, '1 composer on shared Work + 3 arrangers on Recordings');

    const reuseAction = h.dispatches.find(
        (d) => d.type === 'update-relationship-state'
            && d.newRelationshipState.linkTypeID === 278
            && d.newRelationshipState.entity0.id === 102
    );
    assert.ok(reuseAction, 'expected performance reuse dispatch for track 2');
    assert.equal(reuseAction.newRelationshipState.attributes.length, 1);
    assert.equal(reuseAction.newRelationshipState.attributes[0].typeID, 1200, 'must attach karaoke attribute');

    const recRecAction = h.dispatches.find(
        (d) => d.type === 'update-relationship-state'
            && d.newRelationshipState.linkTypeID === 226
    );
    assert.ok(recRecAction, 'expected recording-recording karaoke dispatch');
    assert.equal(recRecAction.newRelationshipState.entity0.id, 101, 'entity0 must be original vocal recording');
    assert.equal(recRecAction.newRelationshipState.entity1.id, 102, 'entity1 must be karaoke recording');

    // Second run with same snapshot must skip already-added Work, karaoke rec link, and credits
    const dispatchesBeforeRerun = h.dispatches.length;
    const res2 = await h.api.applySnapshotToEditor(snap, () => {});
    assert.equal(res2.createdWorkCount, 0);
    assert.equal(res2.linkedReuseCount, 0);
    assert.equal(res2.linkedKaraokeRecCount, 0);
    assert.equal(res2.addedRelCount, 0);
    assert.ok(res2.skippedExistingCount >= 5);
    assert.equal(
        h.dispatches.slice(dispatchesBeforeRerun).filter((d) => d.type === 'update-relationship-state').length,
        0,
        'rerun must dispatch zero duplicate relationships'
    );
});

test('falls back to live state.mediums existing Work and allows zero-credit standalone karaoke reuse + optional rec-rec toggle', async () => {
    const existingWork = { entityType: 'work', id: 9001, gid: 'cccc1111-1111-4111-8111-111111111111', name: 'キセキ色' };
    const h = createHarness({
        releaseGid: REL_ID,
        tracks: [
            { id: 101, position: 1, recording: { entityType: 'recording', id: 101, gid: REC1_ID, name: 'キセキ色' } },
            { id: 102, position: 2, recording: { entityType: 'recording', id: 102, gid: REC2_ID, name: 'キセキ色 -instrumental-' } },
        ],
        existingWorksByRecId: {
            101: [{ work: existingWork, artistRels: [] }],
        },
        fetchImpl: async () => { throw new Error('should not fetch artists when zero credits selected'); },
    });

    // Payload only carries track 2 with zero credits (track 1 lives only in MB editor state.mediums)
    const payload = h.api.parsePayloadText(JSON.stringify({
        v: 1,
        releaseId: REL_ID,
        tracks: [
            {
                discNo: 1,
                trackNo: 2,
                title: 'キセキ色 -instrumental-',
                recordingId: REC2_ID,
            },
        ],
    }));

    const plans = h.api.buildTrackPlans(payload);
    assert.equal(plans[0].workMode, 'EXISTING_WORK:9001');
    assert.equal(plans[0].performanceAttr, 'karaoke');
    assert.equal(plans[0].linkKaraokeRecording, true);

    // User unchecks recording-recording karaoke toggle -> only Work reuse with karaoke attr should run
    plans[0].linkKaraokeRecording = false;
    const snap = h.api.snapshotPlansForRun(payload, plans, false);
    const res = await h.api.applySnapshotToEditor(snap, () => {});
    assert.equal(res.noop, false);
    assert.equal(res.linkedReuseCount, 1);
    assert.equal(res.linkedKaraokeRecCount, 0);
    assert.equal(h.dispatches.filter((d) => d.type === 'update-relationship-state' && d.newRelationshipState.linkTypeID === 226).length, 0);
    const perfDispatch = h.dispatches.find((d) => d.type === 'update-relationship-state' && d.newRelationshipState.linkTypeID === 278);
    assert.equal(perfDispatch.newRelationshipState.entity1.id, 9001);
    assert.equal(perfDispatch.newRelationshipState.attributes[0].typeID, 1200);
    assert.equal(h.fetchCalls.length, 0, 'zero-credit standalone reuse must make zero network calls');
});

test('never falls back to position on mismatched ref MBID, guards karaoke-only without vocal Work, and validates rightmost separator + full-width spaces', async () => {
    const MISMATCH_REC_ID = 'aaaa9999-9999-4999-8999-999999999999';
    const h = createHarness({
        releaseGid: REL_ID,
        tracks: [
            { id: 101, position: 1, recording: { entityType: 'recording', id: 101, gid: REC1_ID, name: 'キセキ色' } },
            { id: 102, position: 2, recording: { entityType: 'recording', id: 102, gid: REC2_ID, name: 'キセキ色 -instrumental-' } },
            { id: 103, position: 3, recording: { entityType: 'recording', id: 103, gid: REC3_ID, name: 'Original Karaoke' } },
        ],
        fetchImpl: async () => { throw new Error('should not fetch'); },
    });

    // Rightmost separator + full-width space + whole tail validation
    assert.equal(h.api.stripVersionSuffix('Day / Live and Let Die'), null);
    const rightmost = h.api.analyzeTrackVersion('Rock - Roll - Live');
    assert.equal(rightmost.strippedBase, 'Rock - Roll');
    assert.equal(rightmost.suggestedPerformanceAttr, 'live');
    const fw = h.api.analyzeTrackVersion('Song\u3000/\u3000Off Vocal');
    assert.equal(fw.strippedBase, 'Song');
    assert.equal(fw.suggestedPerformanceAttr, 'karaoke');

    // Mismatched recordingId on workReuseTarget/karaokeRecordingTarget must NOT fall back to track 1 by position
    const badRefPayload = h.api.parsePayloadText(JSON.stringify({
        v: 1,
        releaseId: REL_ID,
        tracks: [
            {
                discNo: 1,
                trackNo: 2,
                title: 'キセキ色 -instrumental-',
                recordingId: REC2_ID,
                workReuseTarget: { discNo: 1, trackNo: 1, title: 'キセキ色', recordingId: MISMATCH_REC_ID },
                karaokeRecordingTarget: { discNo: 1, trackNo: 1, title: 'キセキ色', recordingId: MISMATCH_REC_ID },
                composers: [{ mbid: ART1_ID, name: 'Comp', needsVerification: false }],
            },
            {
                discNo: 1,
                trackNo: 3,
                title: 'Original Karaoke',
                recordingId: REC3_ID,
                composers: [{ mbid: ART1_ID, name: 'Comp', needsVerification: false }],
            },
        ],
    }));
    const badPlans = h.api.buildTrackPlans(badRefPayload);
    assert.equal(badPlans[0].workMode, 'SKIP', 'mismatched ref MBID must not reuse track 1 and karaoke must not CREATE');
    assert.equal(badPlans[0].karaokeSourceRec, null, 'mismatched karaokeRecordingTarget MBID must not fall back to position 1');
    assert.equal(badPlans[1].workMode, 'SKIP', 'bare Original Karaoke must default to SKIP, never CREATE');
    assert.equal(badPlans[1].standaloneInstrumental, true);

    // Karaoke-only payload where live vocal track 1 exists WITHOUT a Work:
    // must NOT CREATE suffixed Work, while still allowing karaoke recording link to track 1!
    const karaokeOnlyPayload = h.api.parsePayloadText(JSON.stringify({
        v: 1,
        releaseId: REL_ID,
        tracks: [
            {
                discNo: 1,
                trackNo: 2,
                title: 'キセキ色 -instrumental-',
                recordingId: REC2_ID,
                composers: [{ mbid: ART1_ID, name: 'Comp', needsVerification: false }],
            },
        ],
    }));
    const kPlans = h.api.buildTrackPlans(karaokeOnlyPayload);
    assert.equal(kPlans[0].workMode, 'SKIP', 'karaoke track without usable vocal Work must NOT default to CREATE');
    assert.equal(kPlans[0].standaloneInstrumental, true);
    assert.equal(kPlans[0].karaokeSourceRec.id, 101);
    assert.equal(kPlans[0].linkKaraokeRecording, true);
});

test('resolves transitive REUSE chains regardless of track order, recomputes untouched defaults on rescan, gates karaoke override, warns on instrumental-marked karaoke, and checks live UUID vs name fallback', async () => {
    const existingWork = { entityType: 'work', id: 9001, gid: 'cccc1111-1111-4111-8111-111111111111', name: 'Song' };
    const REC4_ID = 'aaaa4444-4444-4444-8444-444444444444';
    const h = createHarness({
        releaseGid: REL_ID,
        tracks: [
            { id: 101, position: 1, recording: { entityType: 'recording', id: 101, gid: REC1_ID, name: 'Song' } },
            { id: 102, position: 2, recording: { entityType: 'recording', id: 102, gid: REC2_ID, name: 'Song (TV Size) -instrumental-' } },
            { id: 103, position: 3, recording: { entityType: 'recording', id: 103, gid: REC3_ID, name: 'Song (TV Size)' } },
            { id: 104, position: 4, recording: { entityType: 'recording', id: 104, gid: REC4_ID, name: 'Song (Piano Ver.)' } },
        ],
        existingWorksByRecId: {
            101: [{ work: existingWork, artistRels: [] }],
        },
        fetchImpl: async () => { throw new Error('unused'); },
    });

    // 1) Order-independent transitive REUSE: track 2 (REUSE:1) appears BEFORE track 3 (EXISTING_WORK:9001)
    const chainPayload = h.api.parsePayloadText(JSON.stringify({
        v: 1,
        releaseId: REL_ID,
        tracks: [
            { discNo: 1, trackNo: 2, title: 'Song (TV Size) -instrumental-', recordingId: REC2_ID },
            { discNo: 1, trackNo: 3, title: 'Song (TV Size)', recordingId: REC3_ID },
            { discNo: 1, trackNo: 4, title: 'Song (Piano Ver.)', recordingId: REC4_ID },
        ],
    }));
    const chainPlans = h.api.buildTrackPlans(chainPayload);
    // Track 2 (index 0) reuses track 3 (index 1), track 3 uses EXISTING_WORK:9001 from live track 1
    assert.equal(chainPlans[0].workMode, 'REUSE:1');
    assert.equal(chainPlans[1].workMode, 'EXISTING_WORK:9001');
    // Track 4 (Piano Ver.) starts as instrumental (no karaoke rec link), but has karaokeSourceRec ready for override!
    assert.equal(chainPlans[2].performanceAttr, 'instrumental');
    assert.equal(chainPlans[2].linkKaraokeRecording, false);
    assert.equal(chainPlans[2].karaokeSourceRec.id, 101);
    // Switching Piano Ver. to karaoke in snapshot enables recording link; switching back disables it
    chainPlans[2].performanceAttr = 'karaoke';
    chainPlans[2].linkKaraokeRecording = true;
    const snapEnabled = h.api.snapshotPlansForRun(chainPayload, chainPlans, false);
    assert.equal(snapEnabled.plans[2].linkKaraokeRecording, true);
    chainPlans[2].performanceAttr = 'instrumental';
    const snapDisabled = h.api.snapshotPlansForRun(chainPayload, chainPlans, false);
    assert.equal(snapDisabled.plans[2].linkKaraokeRecording, false);

    const res = await h.api.applySnapshotToEditor(snapDisabled, () => {});
    assert.equal(res.linkedReuseCount, 3, 'all 3 tracks (including REUSE before EXISTING_WORK) must link to shared Work');
    assert.equal(res.linkedKaraokeRecCount, 1, 'TV Size instrumental links karaoke version of -> TV Size vocal (103)');
    const kRecDispatch = h.dispatches.find((d) => d.type === 'update-relationship-state' && d.newRelationshipState.linkTypeID === 226);
    assert.equal(kRecDispatch.newRelationshipState.entity0.id, 103);
    assert.equal(kRecDispatch.newRelationshipState.entity1.id, 102);

    // 2) Rescan after previously unmatched track becomes loaded recomputes untouched defaults (does not freeze stale SKIP)
    const h2 = createHarness({
        releaseGid: REL_ID,
        tracks: [
            { id: 102, position: 2, recording: { entityType: 'recording', id: 102, gid: REC2_ID, name: 'Song -instrumental-' } },
        ],
        fetchImpl: async () => { throw new Error('unused'); },
    });
    const rescanPayload = h2.api.parsePayloadText(JSON.stringify({
        v: 1,
        releaseId: REL_ID,
        tracks: [
            { discNo: 1, trackNo: 1, title: 'Song', recordingId: REC1_ID, composers: [{ mbid: ART1_ID, name: 'A', needsVerification: false }] },
            { discNo: 1, trackNo: 2, title: 'Song -instrumental-', recordingId: REC2_ID },
        ],
    }));
    const beforeExpand = h2.api.buildTrackPlans(rescanPayload, null);
    assert.equal(beforeExpand[1].karaokeSourceRec, null);
    assert.equal(beforeExpand[1].linkKaraokeRecording, false);
    // Simulate disc expansion adding track 1 into state.mediums
    const rec1Obj = { entityType: 'recording', id: 101, gid: REC1_ID, name: 'Song' };
    h2.state.mediums[0][0].tracks.unshift({ position: 1, recording: rec1Obj });
    h2.state.mediums[0][1].unshift({ isSelected: false, recording: rec1Obj, relatedWorks: [], targetTypeGroups: [] });
    const afterExpand = h2.api.buildTrackPlans(rescanPayload, beforeExpand);
    assert.equal(afterExpand[1].karaokeSourceRec.id, 101);
    assert.equal(afterExpand[1].linkKaraokeRecording, true, 'untouched default must recompute to true after disc expands');

    // 3) Explicit Off Vocal track whose existing Work link is marked instrumental still gets manual hint
    const h3 = createHarness({
        releaseGid: REL_ID,
        tracks: [
            { id: 102, position: 1, recording: { entityType: 'recording', id: 102, gid: REC2_ID, name: 'Song (Off Vocal)' } },
        ],
        existingWorksByRecId: {
            102: [{ work: existingWork, artistRels: [] }],
        },
        fetchImpl: async () => { throw new Error('unused'); },
    });
    // Mark existing performance relation with instrumental attribute (582)
    h3.state.mediums[0][1][0].targetTypeGroups[0][1][0].phraseGroups[0].relationships[0].attributes = [
        { typeID: 582, type: { id: 582, gid: 'c031ed4f-c9bb-4394-8cf5-e8ce4db512ae', name: 'instrumental' } },
    ];
    const hintPlans = h3.api.buildTrackPlans(h3.api.parsePayloadText(JSON.stringify({
        v: 1,
        releaseId: REL_ID,
        tracks: [{ discNo: 1, trackNo: 1, title: 'Song (Off Vocal)', recordingId: REC2_ID }],
    })));
    assert.equal(hintPlans[0].existingMissingKaraokeHint, 'instrumental');

    // 4) Canonical live attribute UUID lookup vs name fallback tested separately
    const byUuidOnly = createHarness({ releaseGid: REL_ID, tracks: [], fetchImpl: async () => { throw new Error('unused'); } });
    byUuidOnly.linkedEntities.link_attribute_type = {
        '70007db6-a8bc-46d7-a770-80e6a0bb551a': { id: 578, gid: '70007db6-a8bc-46d7-a770-80e6a0bb551a', name: 'not-used-name' },
    };
    const uuidRes = byUuidOnly.api.buildLinkAttributesTree('live');
    assert.equal(uuidRes.missingAttr, null);
    assert.equal(uuidRes.tree[0].typeID, 578);

    const byNameOnly = createHarness({ releaseGid: REL_ID, tracks: [], fetchImpl: async () => { throw new Error('unused'); } });
    byNameOnly.linkedEntities.link_attribute_type = {
        578: { id: 578, name: 'live' },
    };
    const nameRes = byNameOnly.api.buildLinkAttributesTree('live');
    assert.equal(nameRes.missingAttr, null);
    assert.equal(nameRes.tree[0].typeID, 578);
});

test('guards compound karaoke qualifiers, unaccompanied vocals, ambiguous payload vs partial editor, multi-work medley base, missing requested attribute, and bare Orchestral', async () => {
    const medleyWork1 = { entityType: 'work', id: 9101, gid: 'cccc1111-1111-4111-8111-111111111101', name: 'Other Song A' };
    const medleyWork2 = { entityType: 'work', id: 9102, gid: 'cccc1111-1111-4111-8111-111111111102', name: 'Other Song B' };
    const h = createHarness({
        releaseGid: REL_ID,
        tracks: [
            { id: 101, position: 1, recording: { entityType: 'recording', id: 101, gid: REC1_ID, name: 'Song' } },
            { id: 102, position: 2, recording: { entityType: 'recording', id: 102, gid: REC2_ID, name: 'Song (TV Size Instrumental)' } },
            { id: 103, position: 3, recording: { entityType: 'recording', id: 103, gid: REC3_ID, name: 'Song (TV Size) (Piano Ver.)' } },
        ],
        existingWorksByRecId: {
            101: [{ work: medleyWork1, artistRels: [] }, { work: medleyWork2, artistRels: [] }],
        },
        fetchImpl: async () => { throw new Error('unused'); },
    });

    // 1) 無伴奏 / 无伴奏 must NOT classify as karaoke; bare (Orchestral) must still classify as instrumental
    assert.equal(h.api.analyzeTrackVersion('Song (無伴奏合唱版)').isKaraokeLike, false);
    assert.equal(h.api.analyzeTrackVersion('Song (无伴奏合唱)').isKaraokeLike, false);
    const orch = h.api.analyzeTrackVersion('Song (Orchestral)');
    assert.equal(orch.strippedBase, 'Song');
    assert.equal(orch.suggestedPerformanceAttr, 'instrumental');

    // 2) Compound (TV Size Instrumental) & stacked (TV Size) (Piano Ver.) must NOT link karaoke version of -> full Song;
    //    multi-work medley recording on editor must NOT blindly preselect medleyWork1
    const plans = h.api.buildTrackPlans(h.api.parsePayloadText(JSON.stringify({
        v: 1,
        releaseId: REL_ID,
        tracks: [
            { discNo: 1, trackNo: 2, title: 'Song (TV Size Instrumental)', recordingId: REC2_ID },
            { discNo: 1, trackNo: 3, title: 'Song (TV Size) (Piano Ver.)', recordingId: REC3_ID },
        ],
    })));
    assert.equal(plans[0].karaokeSourceRec, null, 'compound TV Size Instrumental must not guess full-length Song recording');
    assert.equal(plans[1].karaokeSourceRec, null, 'stacked (TV Size) (Piano Ver.) must not guess full-length Song recording');
    assert.equal(plans[0].editorReuseWork, null, 'multi-work medley without unique title match must not guess baseWorks[0]');

    // 3) Ambiguous duplicate vocal tracks in payload must NOT fall back to partially loaded single editor track
    const REC4_ID = 'aaaa4444-4444-4444-8444-444444444444';
    const hAmb = createHarness({
        releaseGid: REL_ID,
        tracks: [
            { id: 101, position: 1, recording: { entityType: 'recording', id: 101, gid: REC1_ID, name: 'Echo' } },
            { id: 102, position: 2, recording: { entityType: 'recording', id: 102, gid: REC2_ID, name: 'Echo -instrumental-' } },
        ],
        existingWorksByRecId: {
            101: [{ work: { entityType: 'work', id: 9201, gid: 'cccc2222-2222-4222-8222-222222222222', name: 'Echo' }, artistRels: [] }],
        },
        fetchImpl: async () => { throw new Error('unused'); },
    });
    const ambPlans = hAmb.api.buildTrackPlans(hAmb.api.parsePayloadText(JSON.stringify({
        v: 1,
        releaseId: REL_ID,
        tracks: [
            { discNo: 1, trackNo: 1, title: 'Echo', recordingId: REC1_ID },
            { discNo: 2, trackNo: 1, title: 'Echo', recordingId: REC4_ID }, // unloaded disc 2 duplicate
            { discNo: 1, trackNo: 2, title: 'Echo -instrumental-', recordingId: REC2_ID },
        ],
    })));
    assert.equal(ambPlans[2].workMode, 'SKIP', 'ambiguous payload duplicate must not fall back to partially loaded editor');
    assert.equal(ambPlans[2].karaokeSourceRec, null);

    // 4) If requested performance attribute cannot be loaded, skip inserting an unqualified performance link
    const hMissingAttr = createHarness({
        releaseGid: REL_ID,
        tracks: [
            { id: 101, position: 1, recording: { entityType: 'recording', id: 101, gid: REC1_ID, name: 'Song' } },
            { id: 102, position: 2, recording: { entityType: 'recording', id: 102, gid: REC2_ID, name: 'Song -instrumental-' } },
        ],
        existingWorksByRecId: {
            101: [{ work: { entityType: 'work', id: 9301, gid: 'cccc3333-3333-4333-8333-333333333333', name: 'Song' }, artistRels: [] }],
        },
        fetchImpl: async () => { throw new Error('unused'); },
    });
    hMissingAttr.linkedEntities.link_attribute_type = {}; // simulate missing karaoke attribute
    const maPayload = hMissingAttr.api.parsePayloadText(JSON.stringify({
        v: 1,
        releaseId: REL_ID,
        tracks: [
            { discNo: 1, trackNo: 1, title: 'Song', recordingId: REC1_ID },
            { discNo: 1, trackNo: 2, title: 'Song -instrumental-', recordingId: REC2_ID },
        ],
    }));
    const maPlans = hMissingAttr.api.buildTrackPlans(maPayload);
    maPlans[1].linkKaraokeRecording = false;
    const maRes = await hMissingAttr.api.applySnapshotToEditor(hMissingAttr.api.snapshotPlansForRun(maPayload, maPlans, false), () => {});
    assert.equal(maRes.linkedReuseCount, 0, 'must NOT insert unqualified performance link when requested attribute is unavailable');
    assert.equal(maRes.warnings.length, 1);
    assert.equal(
        hMissingAttr.dispatches.filter((d) => d.type === 'update-relationship-state' && d.newRelationshipState.linkTypeID === 278).length,
        0
    );
});
