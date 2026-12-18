# Client startup loading screen

The startup screen is enabled by default in graphical clients that load the
agent. Dedicated server startup never opens it. To disable the screen, use
`-Dapocbr.clientStartupScreen.enabled=false`.

For local testing, add a delay to the client JVM.

```text
-Dapocbr.clientStartupScreen.delayMillis=45000
```

The delay defaults to zero and is capped at 120 seconds. The 45-second example exposes the full
welcome sequence and at least one randomized message during a local test.
The loader also works with experimental multiplayer Lua preparation disabled.

The welcome is shown first for five seconds. The fixed waiting message follows
for 20 seconds, then the session shuffles four Portuguese messages and rotates
through them every 20 seconds. The headline fades between messages. The smaller
label shows the mod ID during file registration, mod texture-pack loading, Lua
folder scans, and Lua execution. It shows a game-script label while loading
base Lua and a generic preparation label during startup work without a current
mod, including the artificial delay. The whole screen fades over the first
normal vanilla frames in about 650 ms. Those frames can show the Terms of Service or logos if
required by the profile and its startup settings.

On Build 42.23.0-RC1, `GameWindow.init()` opens the screen after the render thread
is ready. `LuaManager.LoadDirBase()` provides the optional one-time delay and the
Lua-stage boundary. `ZomboidFileSystem.loadMod(String)` and the mod-aware
`GameWindow.LoadTexturePack(String, int, String)` supply the mod ID while
registering files and loading mod packs. The two-argument `LoadDirBase`
publishes the mod being scanned for Lua files. At execution, the
`RunLuaInternal(String, boolean)` hook observes the mod ID returned by
`ZomboidFileSystem.getModIdForFile(String)` before compilation. A nested Lua
load restores its caller’s status when it returns.
Vanilla retains its own file resolution, order, compiler, and callbacks. The
experimental file prefetch for multiplayer joins starts at
`ConnectToServerState.enter()` and uses the separate `ConnectedToServer` Lua
reset. The startup loading screen does not depend on that feature.

During startup, `RenderThread.lockStepRenderStep()` continues to pump window
events when vanilla has no frame ready. The hook submits up to 30 loading
frames per second from that branch. The hook on the normal display update
composites the artwork after vanilla draws and before it swaps buffers. Before
Lua finishes, vanilla can still present the initial photosensitivity warning.
After Lua finishes, the artwork stays opaque over the intermediate UI frames
submitted by `ModelManager.initAnimationMeshes(false)` while meshes load. This
prevents those frames alternating with the idle loading screen. Once
`GameWindow.mainThreadStart()` completes, the existing 650 ms fade begins on
the first normal frame. The game
thread publishes only status. The render thread draws the text and spinner in a
centered texture at one texture pixel per framebuffer pixel. It draws the
surrounding background separately, so a larger window does not enlarge or blur
the text or require a full-window texture. The render thread releases the
texture at handoff or cancellation. The artificial delay
ends early when the window reports a close request or the thread is interrupted.

The entry to `GameWindow.enter()` starts a 350 ms crossfade from the spinner,
headline, and status to a centered static `Iniciando...` message. This boundary
follows the successful return of `GameWindow.init()`, including the optional
[animation XML prewarm](client-asset-prewarm.md), and precedes the final texture
pack, model, tile depth, and game-boot initialization. The game thread gives
the render thread up to 900 ms to complete and present the transition; the
wait ends on acknowledgement, cancellation, interruption, or timeout. Both
display paths acknowledge the completed transition after their buffer swap.
The message stays visible even during render queue stalls if the final frame
was presented, and its texture is reused until resize or handoff. The normal
650 ms overlay fade still starts on the first frame after startup readiness.
The startup screen does not change the prewarm caches or multiplayer reloads.

The focused Maven package run passed eight startup, logo, and Lua preparation
tests. The startup test transforms the original 42.23.0-RC1 classes and
verifies startup, Lua status, and both display calls. The original JAR SHA-256
was `88987df1947615122ef2e565f16ea61ad8c090e32107efed7511416ca45e436f`.

The packaged agent was exercised on Windows with JDK 25, a disposable client
cache, Steam and experimental prefetch disabled, and a local fixture mod.
The spinner advanced through the fixed and randomized messages during a
40-second delay. The window could be maximized during the delay, the status
showed `Carregando mod StartupSmoke` during Lua execution, and the client
handed off to the vanilla Terms of Service screen and exited normally.
A follow-up launch at 1600×900 verified the native-resolution text and the
status transition from `NestedSmoke` back to `StartupSmoke` after a nested
Lua `require` returned.
The production launcher mod set and a direct handoff to the main menu remain
to be validated.

The model-loading flicker fix adds a regression check for the opacity of early,
intermediate, and normal handoff frames. The focused startup and logo Maven
package run passed all seven tests on JDK 25 and the original archive above.
A separate JVM with the shaded agent and original JAR verified class linkage
and the opaque intermediate-frame decision without opening a window.
The production mod-set visual check
should cover the period between `UI_Loading_ModelsAnimations` and
`UI_Loading_OnGameBoot` with the real client.

The static-message transition passed 12 focused startup, prewarm, and menu
tests on the original archive, including the transformed `GameWindow.init()`
and `enter()` calls with prewarm enabled and disabled, the bounded wait without
a renderer, and failure cleanup. The graphical transition and its exact timing
relative to render stalls in the production client remain to be checked.
