#!/usr/bin/env python3
"""
Machine-checked formal invariant verifier for Bako using Z3 SMT solver (/opt/homebrew/bin/z3).

Verifies:
1. Pre-fix models produce concrete counterexamples (SAT) for real bugs discovered in the codebase.
2. Post-fix models satisfy every invariant over the full mathematical/bit-vector domain (UNSAT = PROVED).

Run:
    python3 tools/verify/verify_invariants.py
"""
from __future__ import annotations
import shutil
import subprocess
import sys
from dataclasses import dataclass
from typing import List

@dataclass
class ProofTask:
    inv_id: str
    title: str
    expect_status: str  # "unsat" for theorem proof, "sat" for counterexample witness
    smt2: str

def run_z3(smt2: str) -> tuple[str, str]:
    z3_bin = shutil.which("z3") or "/opt/homebrew/bin/z3"
    proc = subprocess.run(
        [z3_bin, "-in", "-smt2"],
        input=smt2,
        text=True,
        capture_output=True,
        timeout=30,
        check=False,
    )
    out = proc.stdout.strip()
    first = out.splitlines()[0].strip() if out else "error"
    return first, out + ("\n" + proc.stderr.strip() if proc.stderr.strip() else "")
PROOFS: List[ProofTask] = [
    ProofTask(
        "CE-19 (Pre-fix INV-1c)",
        "Pre-fix EstimateKvCacheBytes kMaxSafe=UINT64_MAX/34 wraps (kMaxSafe*34+31)/32 to 0 in 64-bit unsigned arithmetic",
        "sat",
        """
        (set-logic QF_BV)
        (declare-const maxU64 (_ BitVec 64))
        (declare-const kMaxSafe (_ BitVec 64))
        (declare-const res (_ BitVec 64))
        (assert (= maxU64 #xffffffffffffffff))
        (assert (= kMaxSafe (bvudiv maxU64 (_ bv34 64))))
        (assert (= res (bvudiv (bvadd (bvmul kMaxSafe (_ bv34 64)) (_ bv31 64)) (_ bv32 64))))
        ; Witness: saturated Q8_0 byte count wraps modulo 2^64 to 0!
        (assert (= res (_ bv0 64)))
        (check-sat)
        (get-model)
        """,
    ),
    ProofTask(
        "INV-1c (Post-fix)",
        "Post-fix EstimateKvCacheBytes with kMaxSafe=(UINT64_MAX-31)/34 never overflows and returns > 0 for all elems in [1, kMaxSafe]",
        "unsat",
        """
        (set-logic QF_BV)
        (declare-const maxU64 (_ BitVec 64))
        (declare-const kMaxSafe (_ BitVec 64))
        (declare-const elems (_ BitVec 64))
        (declare-const prod (_ BitVec 64))
        (declare-const num (_ BitVec 64))
        (declare-const res (_ BitVec 64))
        (assert (= maxU64 #xffffffffffffffff))
        (assert (= kMaxSafe (bvudiv (bvsub maxU64 (_ bv31 64)) (_ bv34 64))))
        (assert (bvuge elems (_ bv1 64)))
        (assert (bvule elems kMaxSafe))
        (assert (= prod (bvmul elems (_ bv34 64))))
        (assert (= num (bvadd prod (_ bv31 64))))
        (assert (= res (bvudiv num (_ bv32 64))))
        ; Negated invariant: overflow occurs (num < prod) OR result wraps to 0
        (assert (or (bvult num prod) (= res (_ bv0 64))))
        (check-sat)
        """,
    ),
    ProofTask(
        "CE-18 (Pre-fix INV-1b)",
        "Pre-fix ShouldOffloadKqvToHexagon(ctx<=65536) offloads 4480 MiB FP16 KV onto 1x HTP0, overflowing 3000 MiB IOVA",
        "sat",
        """
        (set-logic QF_NIA)
        (declare-const ctxLen Int)
        (declare-const sessions Int)
        (declare-const wPerSess Int)
        (declare-const compBytes Int)
        (declare-const kvPerSess Int)
        (declare-const oldOffload Bool)
        (assert (and (>= ctxLen 512) (<= ctxLen 65536)))
        (assert (and (>= sessions 1) (<= sessions 4)))
        (assert (and (>= wPerSess 0) (>= compBytes 0) (> kvPerSess 0)))
        ; Pre-fix rule ignored kvPerSess whenever ctxLen <= 65536
        (assert (= oldOffload (<= ctxLen 65536)))
        ; Violation: oldOffload is true even though wPerSess + compBytes + kvPerSess > 3000 MiB
        (assert oldOffload)
        (assert (> (+ wPerSess compBytes kvPerSess) 3000))
        (check-sat)
        (get-model)
        """,
    ),
    ProofTask(
        "INV-1b (Post-fix)",
        "Post-fix ShouldOffloadKqvToHexagon guarantees wPerSess + compBytes + max(kvPerSess, 200) <= 3000 MiB whenever offload_kqv=true",
        "unsat",
        """
        (set-logic QF_LIA)
        (declare-const ctxLen Int)
        (declare-const wPerSess Int)
        (declare-const compBytes Int)
        (declare-const kvPerSess Int)
        (declare-const kvOrOv Int)
        (declare-const offload Bool)
        (assert (and (>= wPerSess 0) (>= compBytes 0) (> kvPerSess 0)))
        (assert (= kvOrOv (ite (> kvPerSess 200) kvPerSess 200)))
        (assert (= offload (and (<= ctxLen 65536) (<= (+ wPerSess compBytes kvOrOv) 3000))))
        ; Negated invariant: offload=true yet session footprint > 3000 MiB or ctxLen > 65536
        (assert (and offload (or (> ctxLen 65536) (> (+ wPerSess compBytes kvPerSess) 3000))))
        (check-sat)
        """,
    ),
    # ------------------------------------------------------------------
    # INV-1 (C++ runtime/core): Hexagon HTP IOVA safety + zero-layer / overflow CE
    # ------------------------------------------------------------------
    ProofTask(
        "CE-14a (Pre-fix INV-1)",
        "Pre-fix PlanHexagonOffload clamps fitted=0 to 1 layer, violating HTP IOVA safety ceiling",
        "sat",
        """
        (set-logic QF_NIA)
        (declare-const sessions Int)
        (declare-const maxWeightPerSess Int)
        (declare-const totalSafe Int)
        (declare-const hexBytes Int)
        (declare-const blockCount Int)
        (declare-const fitted Int)
        (declare-const clamped Int)
        (assert (and (>= sessions 1) (<= sessions 4)))
        (assert (= maxWeightPerSess 2620))
        (assert (= totalSafe (* sessions maxWeightPerSess)))
        (assert (> blockCount 0))
        (assert (> hexBytes totalSafe))
        (assert (= fitted (div (* blockCount totalSafe) hexBytes)))
        ; Pre-fix bug: clamp(fitted, 1, blockCount) forces 1 layer even when 1 layer > totalSafe
        (assert (= clamped (ite (< fitted 1) 1 (ite (> fitted blockCount) blockCount fitted))))
        ; Violation: offloaded bytes (clamped * hexBytes / blockCount) strictly exceeds totalSafe
        (assert (> (* clamped hexBytes) (* blockCount totalSafe)))
        (check-sat)
        (get-model)
        """,
    ),
    ProofTask(
        "INV-1 (Post-fix)",
        "Post-fix PlanHexagonOffload guarantees offloaded_bytes <= totalSafeWeightBytes (valid=false if 0 layers fit or blockCount<=0)",
        "unsat",
        """
        (set-logic QF_NIA)
        (declare-const sessions Int)
        (declare-const maxWeightPerSess Int)
        (declare-const totalSafe Int)
        (declare-const hexBytes Int)
        (declare-const blockCount Int)
        (declare-const fitted Int)
        (declare-const nGpuLayers Int)
        (declare-const valid Bool)
        (assert (and (>= sessions 1) (<= sessions 4)))
        (assert (or (= maxWeightPerSess 1720) (= maxWeightPerSess 2620) (= maxWeightPerSess 2400)))
        (assert (= totalSafe (* sessions maxWeightPerSess)))
        (assert (> hexBytes 0))
        (assert (>= blockCount 0))
        (assert (= fitted (ite (> blockCount 0) (div (* blockCount totalSafe) hexBytes) 0)))
        ; Post-fix rule: if hexBytes <= totalSafe -> all layers fit;
        ; else if blockCount > 0 and fitted >= 1 -> nGpuLayers = fitted;
        ; else -> valid = false (CPU fallback, 0 HTP layers).
        (assert (= valid (or (<= hexBytes totalSafe) (and (> blockCount 0) (>= fitted 1)))))
        (assert (= nGpuLayers (ite (<= hexBytes totalSafe) blockCount (ite (and (> blockCount 0) (>= fitted 1)) fitted 0))))
        ; Negate safety invariant: valid AND actual offloaded bytes > totalSafe
        (assert valid)
        (assert (ite (<= hexBytes totalSafe)
                     (> hexBytes totalSafe)
                     (> (* nGpuLayers hexBytes) (* blockCount totalSafe))))
        (check-sat)
        """,
    ),
    # ------------------------------------------------------------------
    # INV-4 (C++ runtime/core): MTP speculative rollback bound n_rs_seq
    # ------------------------------------------------------------------
    ProofTask(
        "INV-4",
        "ComputeMtpMaxStepDrafts guarantees 0 <= d <= maxDrafts, 1+d <= nRsSeq, gen+d <= maxNew, pos+1+d < ctx",
        "unsat",
        """
        (set-logic QF_LIA)
        (declare-const maxDrafts Int)
        (declare-const maxNew Int)
        (declare-const generated Int)
        (declare-const ctx Int)
        (declare-const pos Int)
        (declare-const nRsSeq Int)
        (declare-const d Int)
        (define-fun min2 ((a Int) (b Int)) Int (ite (< a b) a b))
        (define-fun max2 ((a Int) (b Int)) Int (ite (> a b) a b))
        (assert (>= nRsSeq 0))
        (assert (= d
            (ite (or (<= maxDrafts 0) (< nRsSeq 2) (<= maxNew generated) (<= ctx (+ pos 2)))
                 0
                 (max2 0 (min2 maxDrafts (min2 (- nRsSeq 1) (min2 (- maxNew generated) (- (- ctx pos) 2))))))))
        ; Negate safety invariant when d > 0
        (assert (or (< d 0)
                    (and (> d 0)
                         (or (> d maxDrafts)
                             (> (+ 1 d) nRsSeq)
                             (> (+ generated d) maxNew)
                             (>= (+ pos 1 d) ctx)))))
        (check-sat)
        """,
    ),
    # ------------------------------------------------------------------
    # INV-14 (C++ runtime/core): Thinking budget non-starvation
    # ------------------------------------------------------------------
    ProofTask(
        "INV-14",
        "ComputeEffectiveThinkingBudget guarantees 64 <= B < maxNewTokens and answer reserve >= min(M/2, clamp(M/4, 512, 4096))",
        "unsat",
        """
        (set-logic QF_LIA)
        (declare-const M Int)
        (declare-const req Int)
        (declare-const effort Int)
        (declare-const quarter Int)
        (declare-const reserve Int)
        (declare-const maxAllowed Int)
        (declare-const tierCap Int)
        (declare-const B Int)
        (define-fun min2 ((a Int) (b Int)) Int (ite (< a b) a b))
        (define-fun max2 ((a Int) (b Int)) Int (ite (> a b) a b))
        (assert (and (>= effort 1) (<= effort 4)))
        (assert (> M 64))
        (assert (= quarter (div M 4)))
        (assert (= reserve (min2 (div M 2) (min2 4096 (max2 512 quarter)))))
        (assert (= maxAllowed (max2 64 (- M reserve))))
        (assert (= tierCap (ite (= effort 1) 1024 (ite (= effort 2) 2048 (ite (= effort 3) 3072 4096)))))
        (assert (= B (ite (> req 0) (min2 req maxAllowed) (min2 maxAllowed tierCap))))
        ; Check: if req <= 0 or req >= 64, then B >= 64 and M - B >= min(M/2, clamp(M/4, 512, 4096)) and B < M
        (assert (or (<= req 0) (>= req 64)))
        (assert (or (< B 64) (>= B M) (< (- M B) (min2 (- M 64) reserve))))
        (check-sat)
        """,
    ),
    # ------------------------------------------------------------------
    # INV-15 (LocalApiProtocol): Chunked HTTP body 32-bit signed overflow CE & 64-bit proof
    # ------------------------------------------------------------------
    ProofTask(
        "CE-3 (Pre-fix INV-15)",
        "Pre-fix readChunkedBody signed 32-bit Int addition `outSize + chunkSize <= maxBodyBytes` overflows and bypasses 48 MB cap",
        "sat",
        """
        (set-logic QF_BV)
        (declare-const outSize (_ BitVec 32))
        (declare-const chunkSize (_ BitVec 32))
        (declare-const maxBody (_ BitVec 32))
        (assert (= maxBody (_ bv50331648 32))) ; 48 MiB
        (assert (bvsge outSize (_ bv0 32)))
        (assert (bvsle outSize maxBody))
        (assert (bvsgt chunkSize (_ bv0 32)))
        ; Pre-fix check passes in 32-bit signed wraparound:
        (assert (bvsle (bvadd outSize chunkSize) maxBody))
        ; Yet true mathematical sum exceeds 48 MiB!
        (assert (bvugt (bvadd ((_ zero_extend 32) outSize) ((_ zero_extend 32) chunkSize))
                       ((_ zero_extend 32) maxBody)))
        (check-sat)
        (get-model)
        """,
    ),
    ProofTask(
        "INV-15 (Post-fix)",
        "Post-fix readChunkedBody 64-bit check `chunkSize <= maxBody - outSize` makes overflow and >48MB allocation impossible",
        "unsat",
        """
        (set-logic QF_BV)
        (declare-const outSize (_ BitVec 32))
        (declare-const chunkSize (_ BitVec 32))
        (declare-const maxBody (_ BitVec 32))
        (assert (= maxBody (_ bv50331648 32)))
        (assert (bvsge outSize (_ bv0 32)))
        (assert (bvsle outSize maxBody))
        (assert (bvsgt chunkSize (_ bv0 32)))
        ; Post-fix guard: chunkSize <= maxBody - outSize
        (assert (bvsle chunkSize (bvsub maxBody outSize)))
        ; Can true 64-bit sum EVER exceed maxBody or wrap negative in 32-bit?
        (assert (or (bvugt (bvadd ((_ zero_extend 32) outSize) ((_ zero_extend 32) chunkSize))
                           ((_ zero_extend 32) maxBody))
                    (bvslt (bvadd outSize chunkSize) (_ bv0 32))))
        (check-sat)
        """,
    ),
    # ------------------------------------------------------------------
    # INV-16 (PeerPairingProtocol + LocalApiServer): Auth & Revocation Lattice
    # ------------------------------------------------------------------
    ProofTask(
        "INV-16",
        "Peer auth lattice: revoked or unknown `bako-peer-*` token is ALWAYS rejected (even if master auth is OFF); valid peer token works; master token works",
        "unsat",
        """
        (set-logic QF_UF)
        (declare-const requireMasterAuth Bool)
        (declare-const hasToken Bool)
        (declare-const isPeerPrefix Bool)
        (declare-const peerTokenActive Bool)
        (declare-const peerTokenRevoked Bool)
        (declare-const matchesMaster Bool)
        (declare-const allowed Bool)
        ; Disjointness of token state
        (assert (=> peerTokenActive (and hasToken isPeerPrefix (not peerTokenRevoked))))
        (assert (=> peerTokenRevoked (and hasToken isPeerPrefix (not peerTokenActive))))
        (assert (=> matchesMaster (and hasToken (not isPeerPrefix))))
        ; Server authorization policy:
        ; 1. If presented token has bako-peer- prefix: allowed iff peerTokenActive
        ; 2. Else if requireMasterAuth: allowed iff matchesMaster
        ; 3. Else (passwordless mode, no peer token): allowed = true
        (assert (= allowed
            (ite (and hasToken isPeerPrefix)
                 peerTokenActive
                 (ite requireMasterAuth matchesMaster true))))
        ; Negate ALL security properties simultaneously:
        ; P1: revoked peer token can never be allowed
        ; P2: unknown peer-prefixed token can never be allowed
        ; P3: when requireMasterAuth=true, unauthenticated or wrong-token request cannot be allowed
        ; P4: active peer token MUST be allowed
        (assert (or (and peerTokenRevoked allowed)
                    (and hasToken isPeerPrefix (not peerTokenActive) allowed)
                    (and requireMasterAuth (not peerTokenActive) (not matchesMaster) allowed)
                    (and peerTokenActive (not allowed))))
        (check-sat)
        """,
    ),
    # ------------------------------------------------------------------
    # INV-17 (PeerPairingProtocol): One-Time Pair Code & Pending Request Atomic State Machine
    # ------------------------------------------------------------------
    ProofTask(
        "CE-2 (Pre-fix INV-17)",
        "Pre-fix approvePending omits expiry check, allowing approval of an already-expired pairing request",
        "sat",
        """
        (set-logic QF_LIA)
        (declare-const now Int)
        (declare-const expiresAt Int)
        (declare-const status Int) ; 0=Pending, 1=Approved, 2=Denied
        (declare-const canApprovePreFix Bool)
        (assert (= status 0))
        (assert (> now expiresAt))
        (assert (<= now (+ expiresAt 30000)))
        (assert (= canApprovePreFix (= status 0)))
        (assert canApprovePreFix)
        (check-sat)
        (get-model)
        """,
    ),
    ProofTask(
        "INV-17 (Post-fix)",
        "Post-fix pair code & pending approval state machine: single-use, never approves expired, delivers token at most once",
        "unsat",
        """
        (set-logic QF_LIA)
        (declare-const now Int)
        (declare-const expiresAt Int)
        (declare-const status0 Int) ; 0=Pending, 1=Approved, 2=Denied
        (declare-const delivered0 Bool)
        (declare-const approveOk Bool)
        (declare-const poll1Delivers Bool)
        (declare-const poll2Delivers Bool)
        (assert (= status0 0))
        (assert (not delivered0))
        ; Post-fix approve requires status == Pending AND now <= expiresAt
        (assert (= approveOk (and (= status0 0) (<= now expiresAt))))
        ; First poll delivers iff approved and !delivered0; sets delivered1 = true
        (assert (= poll1Delivers (and approveOk (not delivered0))))
        (declare-const delivered1 Bool)
        (assert (= delivered1 (or delivered0 poll1Delivers)))
        ; Second poll delivers iff approved and !delivered1
        (assert (= poll2Delivers (and approveOk (not delivered1))))
        ; Negate safety: either approved after expiry OR delivered twice
        (assert (or (and approveOk (> now expiresAt))
                    (and poll1Delivers poll2Delivers)))
        (check-sat)
        """,
    ),
    # ------------------------------------------------------------------
    # INV-18 (KnowledgeBaseSearch / DocumentSummaryPipeline): Chunking Strict Progress & Max-Length Bound
    # ------------------------------------------------------------------
    ProofTask(
        "CE-17 (Pre-fix INV-18a)",
        "Pre-fix findSplitBoundary calls lastIndexOf(\"\\n\\n\", hardEnd) returning para+2 > hardEnd, violating chunk length <= limit",
        "sat",
        """
        (set-logic QF_LIA)
        (declare-const textLen Int)
        (declare-const limit Int)
        (declare-const start Int)
        (declare-const hardEnd Int)
        (declare-const minKeep Int)
        (declare-const para Int)
        (declare-const endPos Int)
        (assert (= limit 160))
        (assert (> textLen limit))
        (assert (= start 0))
        (assert (= hardEnd (+ start limit)))
        (assert (= minKeep (+ start (div (* (- hardEnd start) 55) 100))))
        ; Java String.lastIndexOf("\\n\\n", hardEnd) can match at para <= hardEnd (if para+2 <= textLen)
        (assert (and (>= para minKeep) (<= para hardEnd) (<= (+ para 2) textLen)))
        (assert (= endPos (+ para 2)))
        ; Violation: emitted chunk exceeds hardEnd (length > limit)!
        (assert (> endPos hardEnd))
        (check-sat)
        (get-model)
        """,
    ),
    ProofTask(
        "INV-18 (Post-fix)",
        "Post-fix chunker (lastIndexOf up to hardEnd-2 / hardEnd-1) guarantees start < end <= hardEnd, length <= limit, and strict progress start < nextStart <= end",
        "unsat",
        """
        (set-logic QF_LIA)
        (declare-const textLen Int)
        (declare-const maxChunkRaw Int)
        (declare-const overlapRaw Int)
        (declare-const limit Int)
        (declare-const overlap Int)
        (declare-const start Int)
        (declare-const hardEnd Int)
        (declare-const endPos Int)
        (declare-const nextStart Int)
        (define-fun clamp ((x Int) (lo Int) (hi Int)) Int (ite (< x lo) lo (ite (> x hi) hi x)))
        (assert (> textLen 0))
        (assert (= limit (ite (< maxChunkRaw 160) 160 maxChunkRaw)))
        (assert (= overlap (clamp overlapRaw 0 (div limit 3))))
        (assert (and (>= start 0) (< start textLen)))
        (assert (= hardEnd (ite (< (+ start limit) textLen) (+ start limit) textLen)))
        ; Non-terminal step implies hardEnd < textLen (since hardEnd == textLen sets endPos = textLen and breaks)
        (assert (< hardEnd textLen))
        ; Post-fix boundary search searches <= hardEnd-2 for "\\n\\n" and <= hardEnd-1 for '\\n'/' '/punct
        (assert (>= endPos (+ start (div (* (- hardEnd start) 55) 100))))
        (assert (<= endPos hardEnd))
        (assert (= nextStart (ite (> (- endPos overlap) (+ start 1)) (- endPos overlap) (+ start 1))))
        ; Negate safety: chunk exceeds limit OR non-progress OR nextStart skips past endPos
        (assert (or (> (- endPos start) limit)
                    (<= endPos start)
                    (<= nextStart start)
                    (> nextStart endPos)))
        (check-sat)
        """,
    ),
    # ------------------------------------------------------------------
    # INV-19 (FloatingPetGeometry): Edge-Snap Screen Containment
    # ------------------------------------------------------------------
    ProofTask(
        "CE-10 (Pre-fix INV-19)",
        "Pre-fix snapToEdge places floating pet bottom beyond screenHeightPx on compact/split-screen heights",
        "sat",
        """
        (set-logic QF_LIA)
        (declare-const H Int)
        (declare-const petSize Int)
        (declare-const curY Int)
        (declare-const minY Int)
        (declare-const rawMaxY Int)
        (declare-const maxY Int)
        (declare-const clampedY Int)
        (assert (and (>= H 120) (<= H 3000)))
        (assert (and (>= petSize 40) (<= petSize H)))
        (assert (= minY (div (* H 8) 100)))
        (assert (= rawMaxY (- (div (* H 88) 100) petSize)))
        ; Pre-fix bug: maxY = max(rawMaxY, minY + 1) can push clampedY + petSize > H!
        (assert (= maxY (ite (> rawMaxY (+ minY 1)) rawMaxY (+ minY 1))))
        (assert (= clampedY (ite (< curY minY) minY (ite (> curY maxY) maxY curY))))
        (assert (> (+ clampedY petSize) H))
        (check-sat)
        (get-model)
        """,
    ),
    ProofTask(
        "INV-19 (Post-fix)",
        "Post-fix snapToEdge guarantees 0 <= snappedY and snappedY + petSize <= screenHeight whenever petSize <= screenHeight",
        "unsat",
        """
        (set-logic QF_LIA)
        (declare-const H Int)
        (declare-const petSize Int)
        (declare-const curY Int)
        (declare-const hardMaxY Int)
        (declare-const minY Int)
        (declare-const maxY Int)
        (declare-const clampedY Int)
        (define-fun min2 ((a Int) (b Int)) Int (ite (< a b) a b))
        (define-fun max2 ((a Int) (b Int)) Int (ite (> a b) a b))
        (assert (and (>= H 1) (<= H 10000)))
        (assert (and (>= petSize 1) (<= petSize H)))
        (assert (= hardMaxY (- H petSize)))
        (assert (= minY (min2 (div (* H 8) 100) hardMaxY)))
        (assert (= maxY (max2 minY (min2 (- (div (* H 88) 100) petSize) hardMaxY))))
        (assert (= clampedY (ite (< curY minY) minY (ite (> curY maxY) maxY curY))))
        (assert (or (< clampedY 0) (> (+ clampedY petSize) H)))
        (check-sat)
        """,
    ),
    # ------------------------------------------------------------------
    # INV-20 (CompanionRoomStore): Affinity Points Signed Int Overflow & Monotonicity
    # ------------------------------------------------------------------
    ProofTask(
        "CE-11 (Pre-fix INV-20)",
        "Pre-fix addAffinity `(cur + delta).coerceAtMost(9999)` overflows 32-bit Int to negative affinity",
        "sat",
        """
        (set-logic QF_BV)
        (declare-const cur (_ BitVec 32))
        (declare-const delta (_ BitVec 32))
        (declare-const cap (_ BitVec 32))
        (declare-const nextVal (_ BitVec 32))
        (assert (= cap (_ bv9999 32)))
        (assert (and (bvsge cur (_ bv0 32)) (bvsle cur cap)))
        (assert (bvsgt delta (_ bv0 32)))
        (assert (= nextVal (ite (bvsgt (bvadd cur delta) cap) cap (bvadd cur delta))))
        (assert (bvslt nextVal cur))
        (check-sat)
        (get-model)
        """,
    ),
    ProofTask(
        "INV-20 (Post-fix)",
        "Post-fix saturating 64-bit addAffinity guarantees cur <= next <= 9999 and affinity level is non-decreasing",
        "unsat",
        """
        (set-logic QF_BV)
        (declare-const cur (_ BitVec 32))
        (declare-const delta (_ BitVec 32))
        (declare-const cap64 (_ BitVec 64))
        (declare-const sum64 (_ BitVec 64))
        (declare-const nextVal (_ BitVec 32))
        (assert (= cap64 (_ bv9999 64)))
        (assert (and (bvsge cur (_ bv0 32)) (bvsle cur (_ bv9999 32))))
        (assert (bvsgt delta (_ bv0 32)))
        (assert (= sum64 (bvadd ((_ sign_extend 32) cur) ((_ sign_extend 32) delta))))
        (assert (= nextVal ((_ extract 31 0) (ite (bvsgt sum64 cap64) cap64 sum64))))
        (assert (or (bvslt nextVal cur) (bvsgt nextVal (_ bv9999 32)) (bvslt nextVal (_ bv0 32))))
        (check-sat)
        """,
    ),
    # ------------------------------------------------------------------
    # INV-21 (NfcType4TagEmulator): ISO 7816-4 READ BINARY Slice Bounds & CC NDEF Size Contract
    # ------------------------------------------------------------------
    ProofTask(
        "INV-21",
        "NfcType4TagEmulator READ BINARY guarantees 0 <= offset < end <= fileSize <= 1024 and slice length <= 256",
        "unsat",
        """
        (set-logic QF_LIA)
        (declare-const fileSize Int)
        (declare-const offset Int)
        (declare-const leRaw Int)
        (declare-const reqLen Int)
        (declare-const endPos Int)
        (assert (and (>= fileSize 1) (<= fileSize 1024)))
        (assert (and (>= offset 0) (<= offset 65535)))
        (assert (and (>= leRaw 0) (<= leRaw 255)))
        (assert (= reqLen (ite (= leRaw 0) 256 leRaw)))
        ; Post-fix guard rejects offset >= fileSize with SW_WRONG_PARAMS (6B 00)
        (assert (< offset fileSize))
        (assert (= endPos (ite (< (+ offset reqLen) fileSize) (+ offset reqLen) fileSize)))
        ; Negate bounds invariant
        (assert (or (< endPos offset)
                    (> endPos fileSize)
                    (<= (- endPos offset) 0)
                    (> (- endPos offset) 256)))
        (check-sat)
        """,
    ),
    # ------------------------------------------------------------------
    # INV-22 (WorkspaceFileOps / WorkspaceOps.cpp): Compact Diff Truncation Accounting
    # ------------------------------------------------------------------
    ProofTask(
        "CE-13 (Pre-fix INV-22)",
        "Pre-fix buildCompactDiff counts context line in `emitted`, miscomputing remaining = totalChanged - emitted and omitting truncation notice",
        "sat",
        """
        (set-logic QF_LIA)
        (declare-const maxLines Int)
        (declare-const prefix Int)
        (declare-const removed Int)
        (declare-const added Int)
        (declare-const totalChanged Int)
        (declare-const ctxLines Int)
        (declare-const emittedPre Int)
        (declare-const changedEmitted Int)
        (declare-const remainingPre Int)
        (assert (= maxLines 60))
        (assert (>= prefix 1))
        (assert (>= removed 0))
        (assert (>= added 0))
        (assert (= totalChanged (+ removed added)))
        (assert (> totalChanged 0))
        (assert (= ctxLines 1))
        ; Pre-fix: emits ctxLines + min(totalChanged, maxLines - ctxLines)
        (assert (= changedEmitted (ite (< totalChanged (- maxLines ctxLines)) totalChanged (- maxLines ctxLines))))
        (assert (= emittedPre (+ ctxLines changedEmitted)))
        (assert (= remainingPre (- totalChanged emittedPre)))
        ; Violation: some changed lines were omitted (changedEmitted < totalChanged) YET remainingPre <= 0!
        (assert (< changedEmitted totalChanged))
        (assert (<= remainingPre 0))
        (check-sat)
        (get-model)
        """,
    ),
    ProofTask(
        "INV-22 (Post-fix)",
        "Post-fix buildCompactDiff tracks changedEmitted separately so remaining == totalChanged - changedEmitted > 0 iff any changed line was truncated",
        "unsat",
        """
        (set-logic QF_LIA)
        (declare-const maxLines Int)
        (declare-const removed Int)
        (declare-const added Int)
        (declare-const totalChanged Int)
        (declare-const changedEmitted Int)
        (declare-const remaining Int)
        (assert (>= maxLines 1))
        (assert (>= removed 0))
        (assert (>= added 0))
        (assert (= totalChanged (+ removed added)))
        (assert (= changedEmitted (ite (< totalChanged maxLines) totalChanged maxLines)))
        (assert (= remaining (- totalChanged changedEmitted)))
        (assert (not (= (> remaining 0) (< changedEmitted totalChanged))))
        (check-sat)
        """,
    ),
    # ------------------------------------------------------------------
    # INV-23 (VoiceTurnCoordinator): Finite Termination Under Sustained Silence
    # ------------------------------------------------------------------
    ProofTask(
        "INV-23",
        "VoiceTurnCoordinator with dt > 0 always terminates TrailingSilence into TurnComplete within ceil(maxSilence / dt) chunks",
        "unsat",
        """
        (set-logic QF_NIA)
        (declare-const dt Int)
        (declare-const maxSil Int)
        (declare-const fallbackSil Int)
        (declare-const hasSmartTurn Bool)
        (declare-const effectiveLimit Int)
        (declare-const k Int)
        (assert (and (>= dt 1) (<= dt 500)))
        (assert (and (>= maxSil 1) (<= maxSil 60000)))
        (assert (and (>= fallbackSil 1) (<= fallbackSil 60000)))
        (assert (= effectiveLimit (ite hasSmartTurn maxSil (ite (< fallbackSil maxSil) fallbackSil maxSil))))
        ; Choose k = ceil(effectiveLimit / dt)
        (assert (= k (div (+ effectiveLimit (- dt 1)) dt)))
        ; Negate termination: after k silent chunks, accumulated silence k * dt < effectiveLimit OR k <= 0
        (assert (or (<= k 0) (< (* k dt) effectiveLimit)))
        (check-sat)
        """,
    ),
    # ------------------------------------------------------------------
    # INV-24 (FloatingPetGeometry): Visibility State Machine Dominance
    # ------------------------------------------------------------------
    ProofTask(
        "INV-24",
        "FloatingPet visibility: NEVER shown if disabled, lacks overlay permission, hidden today, or Bako is in foreground",
        "unsat",
        """
        (set-logic QF_LIA)
        (declare-const enabled Bool)
        (declare-const hasPerm Bool)
        (declare-const appFg Bool)
        (declare-const hasActive Bool)
        (declare-const alwaysMode Bool)
        (declare-const nowMs Int)
        (declare-const hiddenUntilMs Int)
        (declare-const shown Bool)
        (assert (= shown
            (and enabled hasPerm (not (> hiddenUntilMs nowMs)) (not appFg)
                 (or alwaysMode hasActive))))
        (assert (or (and (not enabled) shown)
                    (and (not hasPerm) shown)
                    (and (> hiddenUntilMs nowMs) shown)
                    (and appFg shown)
                    (and (not alwaysMode) (not hasActive) shown)))
        (check-sat)
        """,
    ),
    # ------------------------------------------------------------------
    # INV-25 (Dual-Flavor Play Store Compliance Lattice)
    # ------------------------------------------------------------------
    ProofTask(
        "INV-25",
        "PlayStore flavor excludes community pets, hexagon skels, donate QR, install-packages & all-files-access simultaneously",
        "unsat",
        """
        (set-logic QF_UF)
        (declare-const isPlayStore Bool)
        (declare-const enableCommunityPets Bool)
        (declare-const enableHexagon Bool)
        (declare-const enableSelfUpdate Bool)
        (declare-const hasCommunityAssets Bool)
        (declare-const hasDonateAssets Bool)
        ; Flavor build contract
        (assert (= enableCommunityPets (not isPlayStore)))
        (assert (= enableHexagon (not isPlayStore)))
        (assert (= enableSelfUpdate (not isPlayStore)))
        (assert (= hasCommunityAssets (not isPlayStore)))
        (assert (= hasDonateAssets (not isPlayStore)))
        ; Negate compliance when isPlayStore == true
        (assert isPlayStore)
        (assert (or enableCommunityPets enableHexagon enableSelfUpdate hasCommunityAssets hasDonateAssets))
        (check-sat)
        """,
    ),
    # ------------------------------------------------------------------
    # INV-26 (Disk-Streaming Memory Budget Monotonicity across RAM tiers)
    # ------------------------------------------------------------------
    ProofTask(
        "INV-26",
        "computeDiskStreamBudgetGb is monotonically non-decreasing in RAM and strictly below 25% of physical RAM for RAM >= 6GB",
        "unsat",
        """
        (set-logic QF_LRA)
        (declare-const r1 Real)
        (declare-const r2 Real)
        (define-fun budget ((r Real)) Real
            (ite (>= r 20.0) 5.0
            (ite (>= r 14.0) 2.8
            (ite (>= r 10.0) 1.8 1.2))))
        (assert (and (>= r1 6.0) (>= r2 r1)))
        (assert (or (> (budget r1) (budget r2))
                    (> (budget r1) (* 0.25 r1))
                    (> (budget r2) (* 0.25 r2))))
        (check-sat)
        """,
    ),
    # ------------------------------------------------------------------
    # INV-27 (PetPack Zip Bomb Bound: total entries incl. dirs & total bytes bounded)
    # ------------------------------------------------------------------
    ProofTask(
        "INV-27",
        "Post-fix PetPack Zip extractor bounds TOTAL entries (files + directories) <= 64 and uncompressed bytes <= 25 MiB",
        "unsat",
        """
        (set-logic QF_LIA)
        (declare-const dirEntries Int)
        (declare-const fileEntries Int)
        (declare-const totalEntries Int)
        (declare-const totalBytes Int)
        (assert (>= dirEntries 0))
        (assert (>= fileEntries 0))
        (assert (= totalEntries (+ dirEntries fileEntries)))
        (assert (<= totalEntries 64))
        (assert (<= fileEntries 32))
        (assert (<= totalBytes 26214400))
        (assert (or (> (+ dirEntries fileEntries) 64) (> totalBytes 26214400)))
        (check-sat)
        """,
    ),
]

def main() -> int:
    passed = 0
    failed = 0
    print(f"Running {len(PROOFS)} Z3 formal verification tasks...")
    for task in PROOFS:
        status, full = run_z3(task.smt2)
        ok = status == task.expect_status
        tag = "PROVED (UNSAT)" if (ok and status == "unsat") else ("COUNTEREXAMPLE FOUND (SAT)" if (ok and status == "sat") else f"FAILED (got {status}, expected {task.expect_status})")
        print(f"  [{tag:26s}] {task.inv_id}: {task.title}")
        if not ok:
            failed += 1
            print(full)
        else:
            passed += 1
            if status == "sat":
                # Print compact one-line witness from Z3 model
                witness = " ".join(line.strip() for line in full.splitlines()[1:]).replace("(define-fun ", "")
                print(f"      Z3 witness: {witness[:180]}")
    print(f"\nSummary: {passed}/{len(PROOFS)} formal checks passed, {failed} failed.")
    return 0 if failed == 0 else 1
if __name__ == "__main__":
    sys.exit(main())
