using UnityEditor;
using UnityEditor.SceneManagement;
using UnityEngine;

/// <summary>
/// Drives the Unity editor to update the serialized CaterpillarController.speed
/// on the Game5-caterpillar GameObject (do not hand-edit scene YAML).
/// Run via: unity command run_script --file .../SetCaterpillarSpeed.cs
///          --entry SetCaterpillarSpeed.Run --args '[[0.5]]'
/// </summary>
public static class SetCaterpillarSpeed
{
    public static string Run(float speed)
    {
        var scene = EditorSceneManager.OpenScene(
            "Assets/Scenes/Game5-FingerTapSpeed.unity", OpenSceneMode.Single);

        // There are two active GameObjects named "Game5-caterpillar" in this
        // scene; only one has the controller.
        CaterpillarController cc = null;
        var all = Resources.FindObjectsOfTypeAll<GameObject>();
        foreach (var candidate in all)
        {
            if (candidate.name != "Game5-caterpillar" || candidate.scene != scene) continue;
            var found = candidate.GetComponent<CaterpillarController>();
            if (found != null)
            {
                cc = found;
                break;
            }
        }
        if (cc == null)
        {
            return "ERROR: CaterpillarController not found on any Game5-caterpillar";
        }

        float before = cc.speed;
        cc.speed = speed;
        EditorSceneManager.MarkSceneDirty(scene);
        bool saved = EditorSceneManager.SaveScene(scene);
        return string.Format("scene={0} isDirty={1} speed {2} -> {3} saved={4}",
            scene.path, scene.isDirty, before, cc.speed, saved);
    }
}
