using System.Collections;
using System.Collections.Generic;
using UnityEngine;
using System.Timers;
using JetBrains.Annotations;
using TMPro;
using UnityEngine.Events;


public class Game5Workflow : MonoBehaviour
{
    // Start is called before the first frame update
    private int FingerTapCount; 
    private float Distance;

    // maximum distance needed to slow down the caterpillar
    private float MaxDistanceThreshold = 0.3f;
    private int TimerDuration = 30; //TODO: change to 30
    //private bool MinAngleExceeded = false;
    private bool fingerTouching = false;
    private bool fingerSeparated = false;
    
    public float bufferTime = 1f;
    private float tappingBuffer;
    private bool buffered = false;

    private HandMovementControl HandMovementControl;

    private Game5Score Score;

    private int MaxAttempts = 5;
    private int CurrentAttempt = 0;
    private DataReceiver DataReceiver;
    private GameStepInstructionShower GameStepInstructionShower;
    private PoseVisibilityWarner PoseVisibilityWarner;
    private RoundResultShower RoundResultShower;
    private Timer Timer;
    private GameStage CurrentStage = GameStage.PRE_GAME;

    [SerializeField] private TMP_Text ScoreText;
    [SerializeField] public GameObject caterpillar;
    public UnityEvent gameEvent;

    public List<GameObject> Game5Score = new List<GameObject>();

    private const float MAX_SCALE = 0.9f;
    private const float MIN_SCALE = 0.1f;

    private enum GameStage
    {
        PRE_GAME,

        HAND_POSITION_INSTRUCTION,

        INDEX_INSTRUCTION,

        INDEX_GAME,

        ROUND_RESULT_INDEX,

        MIDDLE_INSTRUCTION,

        MIDDLE_GAME,

        ROUND_RESULT_MIDDLE,

        RING_INSTRUCTION,

        RING_GAME,

        ROUND_RESULT_RING,

        PINKIE_INSTRUCTION,

        PINKIE_GAME,

        ROUND_RESULT_PINKIE,

        ROUND_RESULT,

        FINISHED
    }

    void Start()
    {
        FingerTapCount = 0;
        CurrentStage = GameStage.PRE_GAME;
        Score = new Game5Score();
        Score.MarkStartTime();
        DataReceiver = GameManager.Instance.DataReceiver;
        GameStepInstructionShower = GetComponent<GameStepInstructionShower>();
        // game 5 only tracks the hand, so pause on the hand going out of frame
        // instead of the upper body
        PoseVisibilityWarner = GetComponent<PoseVisibilityWarner>();
        PoseVisibilityWarner.visibilitySource = PoseVisibilityWarner.VisibilitySource.LeftHand;
        RoundResultShower = GetComponent<RoundResultShower>();
        HandMovementControl = GetComponent<HandMovementControl>();
        Timer = GetComponent<Timer>();
        initializeCurrentStage();

        tappingBuffer = bufferTime;
    }


    void updateCaterpillar()
    {
        if (caterpillar == null || caterpillar.GetComponent<CaterpillarController>() == null)
        {
            Debug.LogError("CaterpillarController not found on caterpillar GameObject!");
        }
        //Debug.Log("In update caterpillar");
        if (CurrentStage == GameStage.INDEX_GAME || CurrentStage == GameStage.MIDDLE_GAME || CurrentStage == GameStage.RING_GAME || CurrentStage == GameStage.PINKIE_GAME)
        {
            //Debug.Log("Caterpillar updated");
            caterpillar.GetComponent<CaterpillarController>().moveCaterpillar();
        }
    }

    // Update is called once per frame
    void Update()
    {
        if (!buffered)
        {
            tappingBuffer -= Time.deltaTime;
        }
        
        if (tappingBuffer <= 0.0f)
        {
            buffered = true;
            tappingBuffer = bufferTime;
        }
        Debug.Log($"buffered: {buffered}, fingerTouching: {fingerTouching}, fingerSeparated: {fingerSeparated}, CurrentStage: {CurrentStage}");

        if (buffered && fingerTouching && fingerSeparated)
        {
            updateCaterpillar();
            fingerTouching = false;
            fingerSeparated = false;
            buffered = false;
            tappingBuffer = bufferTime;
            //condition reached, increment score
            FingerTapCount += 1;
            //Debug.Log("Tap count: " + FingerTapCount);
            
            //reset the exceed flags
            
        }
        checkScore();
    }


    void checkScore()
    {
        if (DataReceiver.isLeftHandVisible)
        {
            if (CurrentStage == GameStage.INDEX_GAME)
            {
                Distance = DataReceiver.getLeftIndexFingerDistance();
            } else if (CurrentStage == GameStage.MIDDLE_GAME)
            {
                Distance = DataReceiver.getLeftMiddleFingerDistance();
            } else if (CurrentStage == GameStage.RING_GAME)
            {
                Distance = DataReceiver.getLeftRingFingerDistance();
            } else if (CurrentStage == GameStage.PINKIE_GAME)
            {
                Distance = DataReceiver.getLeftPinkieFingerDistance();
            } else
            {
                return;
            }

            //Debug.Log("Distance: " + Distance);

            if (Distance < MaxDistanceThreshold)
            {
                fingerTouching = true;
            } else
            {
                fingerTouching = false;
                fingerSeparated = true;
            }

        }

        ScoreText.text = string.Format("Score: {0:0.##}", FingerTapCount);//Score.Score

    }


    public void displayScore()
    {
        GameManager.Instance.sendCompoundScore(Score);
    }

    public void onVisibilityLost()
    {

    }

    public void onVisibilityGained()
    {

    }

    /// <summary>
    /// Called when the user presses the Start button on the instruction screen.
    /// Replaces the old automatic countdown: the game only advances when the
    /// user is ready. Guarded to instruction stages so a stray or rapid
    /// double-click can never skip a stage.
    /// </summary>
    public void onStartButtonPressed()
    {
        if (CurrentStage == GameStage.PRE_GAME ||
            CurrentStage == GameStage.HAND_POSITION_INSTRUCTION ||
            CurrentStage == GameStage.INDEX_INSTRUCTION ||
            CurrentStage == GameStage.MIDDLE_INSTRUCTION ||
            CurrentStage == GameStage.RING_INSTRUCTION ||
            CurrentStage == GameStage.PINKIE_INSTRUCTION)
        {
            moveToNextStage();
        }
        else
        {
            Debug.Log("Start button pressed while not in an instruction stage (" + CurrentStage + ") - ignoring.");
        }
    }

    public void moveToNextStage()
    {
        Debug.Log("Prev Stage: " + CurrentStage);
        switch (CurrentStage)
        {
            case GameStage.PRE_GAME:
                CurrentStage = GameStage.HAND_POSITION_INSTRUCTION;
                break;
            case GameStage.HAND_POSITION_INSTRUCTION:
                CurrentStage = GameStage.INDEX_INSTRUCTION;
                break;
            case GameStage.INDEX_INSTRUCTION:
                CurrentStage = GameStage.INDEX_GAME;
                break;
            case GameStage.INDEX_GAME:
                CurrentAttempt += 1;
                Score.AddRound(FingerTapCount);
                CurrentStage = GameStage.ROUND_RESULT_INDEX;
                break;
            case GameStage.ROUND_RESULT_INDEX:
                //Score.AddRound(FingerTapCount);
                CurrentStage = GameStage.MIDDLE_INSTRUCTION;
                break;
            case GameStage.MIDDLE_INSTRUCTION:
                CurrentStage = GameStage.MIDDLE_GAME;
                break;
            case GameStage.MIDDLE_GAME:
                CurrentAttempt += 1;
                Score.AddRound(FingerTapCount);
                CurrentStage = GameStage.ROUND_RESULT_MIDDLE;
                break;
            case GameStage.ROUND_RESULT_MIDDLE:
                //Score.AddRound(FingerTapCount);
                CurrentStage = GameStage.RING_INSTRUCTION;
                break;
            case GameStage.RING_INSTRUCTION:
                CurrentStage = GameStage.RING_GAME;
                break;
            case GameStage.RING_GAME:
                CurrentAttempt += 1;
                Score.AddRound(FingerTapCount);
                CurrentStage = GameStage.ROUND_RESULT_RING;
                break;
            case GameStage.ROUND_RESULT_RING:
                //Score.AddRound(FingerTapCount);
                CurrentStage = GameStage.PINKIE_INSTRUCTION;
                break;
            case GameStage.PINKIE_INSTRUCTION:
                CurrentStage = GameStage.PINKIE_GAME;
                break;
            case GameStage.PINKIE_GAME:
                CurrentAttempt += 1;
                Score.AddRound(FingerTapCount);
                CurrentStage = GameStage.ROUND_RESULT_PINKIE;
                break;
            case GameStage.ROUND_RESULT_PINKIE:
                /*if (CurrentAttempt < MaxAttempts)
                {
                    CurrentStage = GameStage.PRE_GAME;
                }
                else
                {*/
                    //Score.AddRound(FingerTapCount);
                    Score.MarkEndTime();
                    CurrentStage = GameStage.FINISHED;
                //}
                break;
            default:
                //do nothing
                break;
        }
        Debug.Log("Next Stage: " + CurrentStage);

        initializeCurrentStage();
    }

    /// <summary>
    /// On device the visible camera box is the Android app's own
    /// PreviewView, which draws over the Unity canvas, so the hand
    /// overlay for the "palm facing the screen" instruction is rendered
    /// by the Android activity. This just tells it when to show/hide it.
    /// </summary>
    void PushHandGuidanceToAndroid(bool enabled)
    {
#if UNITY_ANDROID && !UNITY_EDITOR
        try
        {
            using (var player = new AndroidJavaClass("com.unity3d.player.UnityPlayer"))
            using (var activity = player.GetStatic<AndroidJavaObject>("currentActivity"))
            {
                if (activity != null)
                {
                    activity.Call("setHandGuidance", enabled);
                }
            }
        }
        catch (System.Exception e)
        {
            Debug.LogWarning($"Game5Workflow: could not push hand guidance to the Android view: {e.Message}");
        }
#endif
    }

    public void initializeCurrentStage()
    {
        // The paused-warning only shows while a round is actually being
        // played, not on instruction or round-result screens.
        PoseVisibilityWarner.isGameInPlay =
            CurrentStage == GameStage.INDEX_GAME ||
            CurrentStage == GameStage.MIDDLE_GAME ||
            CurrentStage == GameStage.RING_GAME ||
            CurrentStage == GameStage.PINKIE_GAME;

        // The hand overlay on the camera preview only appears on the
        // "hold your palm facing the screen" page (rendered on the
        // Android side).
        PushHandGuidanceToAndroid(CurrentStage == GameStage.HAND_POSITION_INSTRUCTION);

        switch (CurrentStage)
        {
            case GameStage.PRE_GAME:
                Debug.Log("Pre-game Start");
                GameManager.Instance.PauseGame();
                PoseVisibilityWarner.ResetTriggers();
                resetScores();
                // No SetInstructionText here: the first page shows the
                // scene's baked-in story text ("there is a long
                // caterpillar...") until the user clicks Next.
                GameStepInstructionShower.ShowInstruction();
                RoundResultShower.Hide();
                HandMovementControl.HideInstruction();
                GameStepInstructionShower.SetStartButtonText("Next");
                Debug.Log("Pre-game End");
                break;
            case GameStage.HAND_POSITION_INSTRUCTION:
                Debug.Log("HAND_POSITION_INSTRUCTION");
                GameManager.Instance.PauseGame();
                PoseVisibilityWarner.ResetTriggers();
                GameStepInstructionShower.SetInstructionText("Hold your hand up so that your palm is facing the screen. Press Next when you are ready.");
                GameStepInstructionShower.ShowInstruction();
                RoundResultShower.Hide();
                GameStepInstructionShower.HideDisplayedContent();
                HandMovementControl.HideInstruction();
                GameStepInstructionShower.SetStartButtonText("Next");
                break;
            case GameStage.INDEX_INSTRUCTION:
                Debug.Log("INDEX_INSTRUCTION");
                GameManager.Instance.PauseGame();
                PoseVisibilityWarner.ResetTriggers();
                GameStepInstructionShower.SetInstructionText("You have 30 seconds to tap as quickly as you can. Let's first start with your index finger. Ready?");
                GameStepInstructionShower.ShowInstruction();
                // GameStepInstructionShower.StartCountdown(InstructionCountdown);
                GameStepInstructionShower.SetDisplayedContent(0);
                GameStepInstructionShower.SetStartButtonText("Start");
                break;
            case GameStage.INDEX_GAME:
                Debug.Log("INDEX_GAME");
                GameManager.Instance.PauseGame();
                PoseVisibilityWarner.ResetTriggers();
                GameStepInstructionShower.HideDisplayedContent();
                GameStepInstructionShower.HideInstruction();
                HandMovementControl.ShowInstruction1();
                Timer.StartTimer(TimerDuration);
                caterpillar.GetComponent<CaterpillarController>().setActive(true);
                break;
            case GameStage.ROUND_RESULT_INDEX:
                Debug.Log("ROUND_RESULT_INDEX");
                GameManager.Instance.PauseGame();
                PoseVisibilityWarner.ResetTriggers();
                caterpillar.GetComponent<CaterpillarController>().Reset();
                GameStepInstructionShower.HideInstruction();
                // RoundResultShower.SetResultText(Score.GetResultForRound());
                RoundResultShower.SetResultText(Score.GetResultForRound());
                bool isLastAttempt = CurrentAttempt == MaxAttempts;
                RoundResultShower.SetNextButtonText(isLastAttempt ? "View Results" : "Jump to Round " + (CurrentAttempt + 1));
                RoundResultShower.Show();
                HandMovementControl.HideInstruction();
                break;
            case GameStage.MIDDLE_INSTRUCTION:
                Debug.Log("MIDDLE_INSTRUCTION");
                resetScores();
                GameManager.Instance.PauseGame();
                PoseVisibilityWarner.ResetTriggers();
                GameStepInstructionShower.SetInstructionText("Now, let's use your middle finger to tap with your thumb. Ready?");
                GameStepInstructionShower.ShowInstruction();
                RoundResultShower.Hide();
                GameStepInstructionShower.SetDisplayedContent(1);
                HandMovementControl.HideInstruction();
                GameStepInstructionShower.SetStartButtonText("Start");
                break;
            case GameStage.MIDDLE_GAME:
                Debug.Log("MIDDLE_GAME");
                GameManager.Instance.PauseGame();
                PoseVisibilityWarner.ResetTriggers();
                GameStepInstructionShower.HideDisplayedContent();
                GameStepInstructionShower.HideInstruction();
                HandMovementControl.ShowInstruction2();
                Timer.StartTimer(TimerDuration);
                caterpillar.GetComponent<CaterpillarController>().setActive(true);
                break;
            case GameStage.ROUND_RESULT_MIDDLE:
                Debug.Log("ROUND_RESULT_MIDDLE");
                GameManager.Instance.PauseGame();
                PoseVisibilityWarner.ResetTriggers();
                GameStepInstructionShower.HideInstruction();
                caterpillar.GetComponent<CaterpillarController>().Reset();
                // RoundResultShower.SetResultText(Score.GetResultForRound());
                RoundResultShower.SetResultText(Score.GetResultForRound());
                isLastAttempt = CurrentAttempt == MaxAttempts;
                RoundResultShower.SetNextButtonText(isLastAttempt ? "View Results" : "Jump to Round " + (CurrentAttempt + 1));
                RoundResultShower.Show();
                HandMovementControl.HideInstruction();
                break;
            case GameStage.RING_INSTRUCTION:
                Debug.Log("RING_INSTRUCTION");
                GameManager.Instance.PauseGame();
                resetScores();
                PoseVisibilityWarner.ResetTriggers();
                GameStepInstructionShower.SetInstructionText("It's time to move on to tapping your ring finger to tap with your thumb. Ready?");
                GameStepInstructionShower.ShowInstruction();
                RoundResultShower.Hide();
                GameStepInstructionShower.SetDisplayedContent(2);
                HandMovementControl.HideInstruction();
                GameStepInstructionShower.SetStartButtonText("Start");
                break;
            case GameStage.RING_GAME:
                Debug.Log("RING_GAME");
                GameManager.Instance.PauseGame();
                PoseVisibilityWarner.ResetTriggers();
                GameStepInstructionShower.HideDisplayedContent();
                GameStepInstructionShower.HideInstruction();
                HandMovementControl.ShowInstruction2();
                Timer.StartTimer(TimerDuration);
                caterpillar.GetComponent<CaterpillarController>().setActive(true);
                break;
            case GameStage.ROUND_RESULT_RING:
                Debug.Log("ROUND_RESULT_RING");
                GameManager.Instance.PauseGame();
                PoseVisibilityWarner.ResetTriggers();
                caterpillar.GetComponent<CaterpillarController>().Reset();
                GameStepInstructionShower.HideInstruction();
                // RoundResultShower.SetResultText(Score.GetResultForRound());
                RoundResultShower.SetResultText(Score.GetResultForRound());
                isLastAttempt = CurrentAttempt == MaxAttempts;
                RoundResultShower.SetNextButtonText(isLastAttempt ? "View Results" : "Jump to Round " + (CurrentAttempt + 1));
                RoundResultShower.Show();
                HandMovementControl.HideInstruction();
                break;
            case GameStage.PINKIE_INSTRUCTION:
                Debug.Log("PINKIE_INSTRUCTION");
                GameManager.Instance.PauseGame();
                PoseVisibilityWarner.ResetTriggers();
                resetScores();
                GameStepInstructionShower.SetInstructionText("Finally, let's use your pinkie finger to tap with your thumb. Ready?");
                GameStepInstructionShower.ShowInstruction();
                RoundResultShower.Hide();
                GameStepInstructionShower.SetDisplayedContent(3);
                HandMovementControl.HideInstruction();
                GameStepInstructionShower.SetStartButtonText("Start");
                break;
            case GameStage.PINKIE_GAME:
                Debug.Log("PINKIE_GAME");
                GameManager.Instance.PauseGame();
                PoseVisibilityWarner.ResetTriggers();
                GameStepInstructionShower.HideDisplayedContent();
                GameStepInstructionShower.HideInstruction();
                HandMovementControl.ShowInstruction2();
                Timer.StartTimer(TimerDuration);
                caterpillar.GetComponent<CaterpillarController>().setActive(true);
                break;
            case GameStage.ROUND_RESULT_PINKIE:
                Debug.Log("ROUND_RESULT_PINKIE");
                GameManager.Instance.PauseGame();
                PoseVisibilityWarner.ResetTriggers();
                caterpillar.GetComponent<CaterpillarController>().Reset();
                GameStepInstructionShower.HideInstruction();
                // RoundResultShower.SetResultText(Score.GetResultForRound());
                RoundResultShower.SetResultText(Score.GetResultForRound());
                //isLastAttempt = CurrentAttempt == MaxAttempts;
                isLastAttempt = true;
                RoundResultShower.SetNextButtonText(isLastAttempt ? "View Results" : "Jump to Round " + (CurrentAttempt + 1));
                RoundResultShower.Show();
                HandMovementControl.HideInstruction();
                break;
            case GameStage.FINISHED:
                Debug.Log("FINISHED");
                RoundResultShower.Hide();
                caterpillar.GetComponent<CaterpillarController>().setActive(false);
                caterpillar.GetComponent<CaterpillarController>().Reset();
                HandMovementControl.HideInstruction();
                Debug.Log("Game Finished");
                // Send the score to Android and exit the Unity viewer; the
                // Android app opens its own results page with the score.
                GameManager.Instance.sendCompoundScoreAndExit(Score);
                break;
            default:
                GameStepInstructionShower.HideInstruction();
                break;
        }
    }

    private void resetScores()
    {
        FingerTapCount = 0;
        Distance = 0;
        fingerTouching = false;

        caterpillar.GetComponent<CaterpillarController>().Reset();
    }

    public void onVisibilityEndured()
    {
        // No-op: instruction screens no longer advance on an automatic
        // countdown. The user presses the Start button on the instruction
        // screen when they are ready (see onStartButtonPressed).
    }

    public void onCheatActivated()
    {
        while (CurrentAttempt < MaxAttempts)
        {
            CurrentAttempt += 1;
            Score.AddRound(10);
        }
        Score.MarkEndTime();
        CurrentStage = GameStage.FINISHED;
        initializeCurrentStage();
    }
}
