using UnityEngine;
using UnityEngine.UI;
using TMPro;
using UnityEngine.Events;

public class PoseVisibilityWarner : MonoBehaviour
{

    private DataReceiver dataReceiver;

    [SerializeField] private GameObject warningObject;

    public string WarningMessage = "Please adjust your position so that your entire upper body is visible.";

    // What this warner uses to decide whether to pause/resume the game.
    // Hand-tracked games (e.g. finger tapping) should set this to LeftHand.
    public enum VisibilitySource
    {
        UpperBody,
        LeftHand
    }

    public VisibilitySource visibilitySource = VisibilitySource.UpperBody;

    public bool isInGameScene = true;

    // When false (e.g. on instruction or round-result screens) the warner
    // stays silent: no warning and no pause/resume. Games that only want the
    // paused warning during active play should toggle this per stage.
    public bool isGameInPlay = true;

    // public bool shouldShowWhenPaused = true;

    public bool shouldPauseWhenNotVisible = true;

    public bool shouldShowWarningWhenPaused = true;

    public float countDownTimeBeforeGameStart = 5.0f;

    public float countDownTimeBeforeGameResume = 3.0f;

    public UnityEvent onVisibilityLost;
    public UnityEvent onVisibilityGained;
    public UnityEvent onVisibilityCountDownEnd;

    private TextMeshProUGUI warningText;

    private bool canVisibilityLostEventTrigger = true;
    private bool canVisibilityGainedEventTrigger = true;
    private bool canVisibilityCountDownEndEventTrigger = true;

    // Start is called once before the first execution of Update after the MonoBehaviour is created
    void Start()
    {
        warningText = warningObject.GetComponentInChildren<TextMeshProUGUI>();
        warningText.text = WarningMessage;
        dataReceiver = GameManager.Instance.DataReceiver;
    }

    // Update is called once per frame
    void Update()
    {
        if (!isGameInPlay)
        {
            HideWarning();
            return;
        }

        if (IsTrackedVisible())
        {
            float visibleTime = SecondsSinceTrackedVisible();
            if (isInGameScene && visibleTime > countDownTimeBeforeGameResume || !isInGameScene && visibleTime > countDownTimeBeforeGameStart)
            {
                // Time.timeScale = 1;
                HideWarning();
                if (canVisibilityCountDownEndEventTrigger)
                {
                    GameManager.Instance.ResumeGame();
                    onVisibilityCountDownEnd.Invoke();
                }
                canVisibilityGainedEventTrigger = false;
                canVisibilityCountDownEndEventTrigger = false;
                canVisibilityLostEventTrigger = true;
            }
            else
            {
                warningText.text = WarningMessage + "\n" + "Game " + (isInGameScene ? "resuming" : "starting") + " in " + (isInGameScene ? countDownTimeBeforeGameResume - visibleTime : countDownTimeBeforeGameStart - visibleTime).ToString("F1") + " seconds.";

                ShowWarning();

                if (canVisibilityGainedEventTrigger)
                {
                    onVisibilityGained.Invoke();
                }
                canVisibilityGainedEventTrigger = false;
                canVisibilityCountDownEndEventTrigger = true;
                canVisibilityLostEventTrigger = true;
            }
        }
        else
        {
            if (isInGameScene && shouldPauseWhenNotVisible)
            {
                warningText.text = WarningMessage + "\n" + "Game paused.";
            }
            else
            {
                warningText.text = WarningMessage;
            }

            ShowWarning();

            if (canVisibilityLostEventTrigger)
            {
                if (shouldPauseWhenNotVisible)
                {
                    GameManager.Instance.PauseGame();
                }
                onVisibilityLost.Invoke();
            }
            canVisibilityGainedEventTrigger = true;
            canVisibilityCountDownEndEventTrigger = true;
            canVisibilityLostEventTrigger = false;
        }
    }

    private bool IsTrackedVisible()
    {
        return visibilitySource == VisibilitySource.LeftHand
            ? dataReceiver.isLeftHandVisible
            : dataReceiver.isUpperBodyVisible;
    }

    private float SecondsSinceTrackedVisible()
    {
        return visibilitySource == VisibilitySource.LeftHand
            ? dataReceiver.secondsSinceLeftHandVisible
            : dataReceiver.secondsSinceUpperBodyVisible;
    }

    private void HideWarning()
    {
        warningObject.SetActive(false);
    }

    private void ShowWarning()
    {
        if (!shouldShowWarningWhenPaused)
        {
            warningObject.SetActive(false);
        } else
        {
            warningObject.SetActive(true);
        }
    }

    public void ResetTriggers()
    {
        canVisibilityGainedEventTrigger = true;
        canVisibilityCountDownEndEventTrigger = true;
        canVisibilityLostEventTrigger = true;
    }
}
