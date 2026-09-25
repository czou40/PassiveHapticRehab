using System;
using UnityEngine;

/// <summary>
/// Coordinate-frame-independent "thumbs up" gesture recognition from MediaPipe hand
/// world landmarks (21 landmarks, standard MediaPipe hand topology).
///
/// The Python tracking script sends *world* landmarks over UDP, so the handedness /
/// mirroring / y-axis convention of the camera does not matter: every check below is
/// expressed as distances or angles inside the hand's own geometry, not relative to
/// the camera axes. This mirrors the classic 2D heuristic:
///
///   - thumb tip (4) above thumb IP (3) and above index MCP (5)
///   - other four fingertips (8, 12, 16, 20) folded below their PIP joints (6, 10, 14, 18)
///   - thumb extended away from the index finger: dist(4,5) > dist(3,5)
///
/// but rephrased so it works in 3D for either hand, at any camera angle:
///   - each of the four fingers is folded: flexed enough at the PIP that the
///     MCP-PIP-tip joint angle drops below ~135 degrees
///   - the thumb is extended away from the hand: dist(tip, indexMCP) > dist(ip, indexMCP)
///   - the thumb tip is past the knuckle line, along the hand's own forward axis
///     (wrist -> middle MCP). A thumbs-down fails this because its thumb points back
///     toward the palm/fist.
/// </summary>
public static class ThumbsUpMath
{
    // MediaPipe hand landmark indices
    public const int Wrist = 0;
    public const int ThumbCmc = 2;
    public const int ThumbIp = 3;
    public const int ThumbTip = 4;
    public const int IndexMcp = 5;
    public const int IndexPip = 6;
    public const int IndexTip = 8;
    public const int MiddleMcp = 9;
    public const int MiddlePip = 10;
    public const int MiddleTip = 12;
    public const int RingMcp = 13;
    public const int RingPip = 14;
    public const int RingTip = 16;
    public const int PinkyMcp = 17;
    public const int PinkyPip = 18;
    public const int PinkyTip = 20;

    public const int LandmarkCount = 21;

    /// <summary>
    /// Core test. All thresholds are ratios/angles, so the result is invariant to
    /// hand scale (landmarks in meters) and to which hand it is.
    /// </summary>
    public static bool IsThumbsUp(Vector3[] lm,
        float foldDotThreshold = -0.707f, // cos(135 deg)
        float thumbExtensionMargin = 1.0f,
        float thumbPastKnuckleCos = 0.2f)
    {
        return Breakdown(lm, foldDotThreshold, thumbExtensionMargin, thumbPastKnuckleCos,
            out _, out _, out _, out _);
    }

    /// <summary>
    /// Same as <see cref="IsThumbsUp"/> but reports each sub-check so callers (or the
    /// debug log) can see which condition failed.
    /// </summary>
    public static bool Breakdown(Vector3[] lm,
        float foldDotThreshold,
        float thumbExtensionMargin,
        float thumbPastKnuckleCos,
        out bool fingersFolded,
        out bool thumbExtendedAway,
        out bool thumbExtended,
        out bool thumbPastKnuckles)
    {
        fingersFolded = true;
        thumbExtendedAway = false;
        thumbExtended = false;
        thumbPastKnuckles = false;

        if (lm == null || lm.Length < LandmarkCount) return false;

        // 1) The four non-thumb fingers are folded: flexed past ~45 degrees at the
        //    PIP, i.e. the MCP-PIP-tip joint angle is below 135 degrees.
        //    Joint angle ~180 (dot(pip->mcp, pip->tip) ~= -1)      => extended/straight
        //    Joint angle ~90  (dot ~= 0, fist curling toward/away the camera) => folded
        //    Joint angle ~45-75 (dot ~= +0.3..+0.7, curl in the visible plane) => folded
        if (FingerPipJointDot(lm, IndexMcp, IndexPip, IndexTip) <= foldDotThreshold)
            fingersFolded = false;
        if (FingerPipJointDot(lm, MiddleMcp, MiddlePip, MiddleTip) <= foldDotThreshold)
            fingersFolded = false;
        if (FingerPipJointDot(lm, RingMcp, RingPip, RingTip) <= foldDotThreshold)
            fingersFolded = false;
        if (FingerPipJointDot(lm, PinkyMcp, PinkyPip, PinkyTip) <= foldDotThreshold)
            fingersFolded = false;

        // 2) Thumb extended away from the hand: thumb tip farther from the index
        //    knuckle than the thumb IP is (i.e. it grew outward, not curled in).
        thumbExtendedAway = Vector3.Distance(lm[ThumbTip], lm[IndexMcp]) >
                            thumbExtensionMargin * Vector3.Distance(lm[ThumbIp], lm[IndexMcp]);

        // 2b) Thumb actually extended: tip beyond its own IP joint.
        thumbExtended = Vector3.Distance(lm[ThumbTip], lm[ThumbCmc]) >
                        Vector3.Distance(lm[ThumbIp], lm[ThumbCmc]);

        // 3) Thumb tip is past the knuckle line, along the hand's forward axis
        //    (wrist -> middle MCP). This rejects thumbs-down, where the thumb points
        //    back toward the folded fingers.
        Vector3 handForward = lm[MiddleMcp] - lm[Wrist];
        Vector3 thumbTipRelative = lm[ThumbTip] - lm[MiddleMcp];
        if (handForward.sqrMagnitude > 1e-6f && thumbTipRelative.sqrMagnitude > 1e-6f)
        {
            float cos = Vector3.Dot(thumbTipRelative.normalized, handForward.normalized);
            thumbPastKnuckles = cos > thumbPastKnuckleCos;
        }

        return fingersFolded && thumbExtendedAway && thumbExtended && thumbPastKnuckles;
    }

    /// <summary>
    /// Dot of (PIP -> MCP) and (PIP -> tip). -1 means the finger is straight
    /// (joint angle 180), +1 means fully folded back on itself (joint angle 0).
    /// </summary>
    private static float FingerPipJointDot(Vector3[] lm, int mcp, int pip, int tip)
    {
        Vector3 pipToMcp = lm[mcp] - lm[pip];
        Vector3 pipToTip = lm[tip] - lm[pip];
        if (pipToMcp.sqrMagnitude < 1e-6f || pipToTip.sqrMagnitude < 1e-6f) return 1f;
        return Vector3.Dot(pipToMcp.normalized, pipToTip.normalized);
    }
}

/// <summary>
/// MonoBehaviour wrapper that turns the per-frame gesture test into a stable
/// "thumbs up" signal with temporal smoothing (a real gesture must be held for a
/// short time) and a cooldown so a held thumbs-up only fires one event.
///
/// Usage:
///   1. Add this component to any object in a scene that has a DataReceiver (it finds
///      one via GetComponent, else GameManager.Instance.DataReceiver).
///   2. Subscribe:  detector.OnThumbsUp += OnThumbsUpFired;
///      or poll:    detector.IsThumbsUp
///   3. Fire button actions from OnThumbsUpFired.
///
/// While DebugLog is on, every state change plus a periodic per-check breakdown are
/// printed to the console so thresholds are easy to tune against a live camera.
/// </summary>
public class ThumbsUpDetector : MonoBehaviour
{
    public enum HandChoice { Left, Right, Any }

    [Header("Hand")]
    [Tooltip("Which hand's landmarks to use. 'Any' uses whichever hand has fresh data.")]
    public HandChoice hand = HandChoice.Left;

    [Header("Tuning (scale independent)")]
    [Tooltip("A finger counts as folded when dot(PIP->MCP, PIP->tip) is above this, i.e. the PIP joint angle is below acos(threshold). Default -0.707 = 135 deg. Raise toward 0 = stricter.")]
    [Range(-1f, 0.5f)] public float foldDotThreshold = -0.707f;
    [Tooltip("Thumb counts as extended away from the hand when dist(thumbTip, indexMCP) > margin * dist(thumbIp, indexMCP).")]
    [Range(0.5f, 2.0f)] public float thumbExtensionMargin = 1.0f;
    [Tooltip("Cosine threshold for the thumb tip pointing past the knuckle line along the hand's forward axis.")]
    [Range(0f, 1f)] public float thumbPastKnuckleCos = 0.2f;

    [Header("Temporal filtering")]
    [Tooltip("Gesture must be raw-detected continuously (modulo gapToleranceMs) for this many seconds before IsThumbsUp becomes true.")]
    public float requireSeconds = 0.25f;
    [Tooltip("Gesture must be absent for this many seconds before IsThumbsUp resets (hysteresis).")]
    public float releaseSeconds = 0.2f;
    [Tooltip("Raw detection may drop for gaps up to this long without resetting the hold timer.")]
    public float gapToleranceMs = 100f;
    [Tooltip("Minimum time between OnThumbsUp events. A thumbs-up held for this long fires only once.")]
    public float cooldownSeconds = 1.5f;
    [Tooltip("Hand data older than this (ms) is treated as 'no hand'.")]
    public float staleDataMs = 250f;

    [Header("Debug")]
    public bool debugLog = true;
    [Tooltip("Log a full check breakdown every N seconds while a hand is present (0 = off).")]
    [Min(0f)] public float debugLogInterval = 1f;

    /// <summary>
    /// Stable, temporally-filtered gesture state.
    /// </summary>
    public bool IsThumbsUp { get; private set; }

    /// <summary>
    /// Fired on the rising edge of the stable state (i.e. when a thumbs-up is
    /// completed and accepted). Respects <see cref="cooldownSeconds"/>.
    /// </summary>
    public event Action OnThumbsUp;
    /// <summary>
    /// Fired on the falling edge of the stable state.
    /// </summary>
    public event Action OnThumbsUpEnd;

    [NonSerialized] private DataReceiver dataReceiver;
    [NonSerialized] private float rawUpSinceMs = -1f;
    [NonSerialized] private long lastRawTrueMs = long.MinValue;
    [NonSerialized] private long lastEventAtMs = long.MinValue;
    [NonSerialized] private float lastBreakdownLogAtMs = 0f;

    private void Awake()
    {
        dataReceiver = GetComponent<DataReceiver>();
        if (dataReceiver == null && GameManager.Instance != null)
        {
            dataReceiver = GameManager.Instance.DataReceiver;
        }
    }

    private void Update()
    {
        if (dataReceiver == null) return;

        Vector3[] lm = GetFreshHandLandmarks();
        bool raw = lm != null && ThumbsUpMath.IsThumbsUp(lm,
            foldDotThreshold, thumbExtensionMargin, thumbPastKnuckleCos);

        long nowMs = System.DateTimeOffset.Now.ToUnixTimeMilliseconds();

        if (debugLog && lm != null && debugLogInterval > 0f &&
            nowMs - lastBreakdownLogAtMs >= (long)(debugLogInterval * 1000f))
        {
            lastBreakdownLogAtMs = nowMs;
            ThumbsUpMath.Breakdown(lm, foldDotThreshold, thumbExtensionMargin, thumbPastKnuckleCos,
                out bool folded, out bool away, out bool extended, out bool past);
            Debug.Log($"[ThumbsUp] raw={raw} fingersFolded={folded} thumbAway={away} thumbExtended={extended} thumbPastKnuckles={past}");
        }

        if (raw) lastRawTrueMs = nowMs;

        if (IsThumbsUp)
        {
            // Release once raw has been false long enough, tolerating short gaps.
            if (!raw && nowMs - lastRawTrueMs >= (long)((releaseSeconds * 1000f) + gapToleranceMs))
            {
                SetState(false);
            }
        }
        else
        {
            // Accumulate toward acceptance; a gap longer than gapToleranceMs without a
            // raw-true frame resets the accumulation.
            if (nowMs - lastRawTrueMs > (long)gapToleranceMs)
            {
                rawUpSinceMs = -1f;
            }
            if (rawUpSinceMs < 0 && raw) rawUpSinceMs = nowMs;
            if (rawUpSinceMs >= 0 && nowMs - rawUpSinceMs >= (long)(requireSeconds * 1000f))
            {
                SetState(true);
            }
        }
    }

    private void SetState(bool up)
    {
        if (up == IsThumbsUp) return;
        IsThumbsUp = up;
        rawUpSinceMs = -1f;

        long nowMs = System.DateTimeOffset.Now.ToUnixTimeMilliseconds();
        if (up)
        {
            bool inCooldown = (nowMs - lastEventAtMs) < (long)(cooldownSeconds * 1000f);
            if (debugLog) Debug.Log("[ThumbsUp] gesture accepted" + (inCooldown ? " (in cooldown, no event)" : ""));
            if (!inCooldown)
            {
                lastEventAtMs = nowMs;
                OnThumbsUp?.Invoke();
            }
        }
        else
        {
            if (debugLog) Debug.Log("[ThumbsUp] gesture released");
            OnThumbsUpEnd?.Invoke();
        }
    }

    private Vector3[] GetFreshHandLandmarks()
    {
        long nowMs = System.DateTimeOffset.Now.ToUnixTimeMilliseconds();
        bool leftFresh = dataReceiver.HasLeftHandData &&
            nowMs - dataReceiver.LeftHandDataTimeStamp <= (long)staleDataMs;
        bool rightFresh = dataReceiver.HasRightHandData &&
            nowMs - dataReceiver.RightHandDataTimeStamp <= (long)staleDataMs;

        Vector3[] lm = null;
        switch (hand)
        {
            case HandChoice.Left: lm = leftFresh ? dataReceiver.LeftHandPositions : null; break;
            case HandChoice.Right: lm = rightFresh ? dataReceiver.RightHandPositions : null; break;
            case HandChoice.Any:
                if (leftFresh || rightFresh)
                {
                    // Prefer the freshest hand
                    lm = (rightFresh && dataReceiver.RightHandDataTimeStamp >= dataReceiver.LeftHandDataTimeStamp)
                        ? dataReceiver.RightHandPositions
                        : dataReceiver.LeftHandPositions;
                }
                break;
        }
        return lm;
    }
}
