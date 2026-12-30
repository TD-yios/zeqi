package com.zeqi.worker.boss;

import com.microsoft.playwright.*;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.service.BossResumeImageService;
import com.zeqi.application.service.BossService;
import com.zeqi.worker.manager.PlaywrightManager;
import com.zeqi.worker.utils.DeliveryBlock;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 真实 Patchright + 真实 Chromium 离线路由集成测试（绝不连接外网招聘站、绝不向真实 HR 发消息）：
 * 1. 验证 CDP Target.createTarget(background=true) 在真实有头浏览器下不抢前台激活标签页，且后台页能完成导航/点击/读取；
 * 2. 验证 preservePlatformPageIfUserBrowsing 在用户停留在聊天页时保留原页并切后台扫描页；
 * 3. 验证 Boss 停招识别、简化层切完整聊天弹窗+二次确认框上传图片简历、以及无图片控件时返回 FAILED 告警。
 */
@EnabledIfEnvironmentVariable(named = "BOSS_CHAT_DOM_TEST", matches = "true")
class BossRealBrowserIntegrationTest {

    static Playwright playwright;

    @BeforeAll
    static void initPlaywright() {
        Path patchrightDir = Path.of("build", "patchright-driver").toAbsolutePath();
        if (Files.isRegularFile(patchrightDir.resolve("package").resolve("cli.js"))) {
            System.setProperty("playwright.cli.dir", patchrightDir.toString());
        }
        var env = new HashMap<>(System.getenv());
        env.put("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1");
        if (!env.containsKey("PLAYWRIGHT_NODEJS_PATH")) {
            Path defaultNode = Path.of("C:\\Program Files\\nodejs\\node.exe");
            if (Files.isRegularFile(defaultNode)) {
                env.put("PLAYWRIGHT_NODEJS_PATH", defaultNode.toString());
            }
        }
        playwright = Playwright.create(new Playwright.CreateOptions().setEnv(env));
    }

    @AfterAll
    static void closePlaywright() {
        if (playwright != null) playwright.close();
    }

    private BrowserContext launchRealPersistentContext(Path profileDir, boolean headless) {
        String chrome = System.getenv("BOSS_TEST_CHROME");
        var opts = new BrowserType.LaunchPersistentContextOptions()
                .setHeadless(headless)
                .setArgs(List.of("--no-first-run", "--no-default-browser-check", "--window-size=1100,760"));
        if (chrome != null && !chrome.isBlank()) {
            opts.setExecutablePath(Path.of(chrome));
        }
        return playwright.chromium().launchPersistentContext(profileDir, opts);
    }

    @Test
    void headedBackgroundTabDoesNotStealActiveTabAndSupportsClickAndRead(@TempDir Path tempDir) throws Exception {
        BrowserContext context = launchRealPersistentContext(tempDir.resolve("profile-headed"), false);
        try {
            Page userTab = context.pages().isEmpty() ? context.newPage() : context.pages().getFirst();
            AtomicBoolean tabSwitchedClicked = new AtomicBoolean(false);
            context.route("http://zeqi.test/**", route -> {
                String url = route.request().url();
                if (url.endsWith("/chat")) {
                    route.fulfill(new Route.FulfillOptions()
                            .setContentType("text/html; charset=utf-8")
                            .setBody("""
                                    <html><head><title>Boss Chat</title></head><body>
                                    <textarea id="draft">正在和HR沟通薪资</textarea>
                                    <script>
                                      window.__visibilityLostCount = 0;
                                      document.addEventListener('visibilitychange', () => {
                                        if (document.visibilityState !== 'visible') window.__visibilityLostCount++;
                                      });
                                    </script>
                                    </body></html>
                                    """));
                } else if (url.endsWith("/api/tab2")) {
                    tabSwitchedClicked.set(true);
                    route.fulfill(new Route.FulfillOptions()
                            .setContentType("application/json; charset=utf-8")
                            .setBody("{\"ok\":true,\"items\":[\"viewed-job-1\"]}"));
                } else {
                    route.fulfill(new Route.FulfillOptions()
                            .setContentType("text/html; charset=utf-8")
                            .setBody("""
                                    <html><head><title>Zhilian Schedule</title></head><body>
                                    <ul class="scheduletab">
                                      <li><a id="tab-viewed" href="javascript:;" onclick="fetch('/api/tab2').then(r=>r.text()).then(t=>{document.getElementById('out').textContent=t})">被查看</a></li>
                                    </ul>
                                    <div id="out"></div>
                                    </body></html>
                                    """));
                }
            });

            userTab.navigate("http://zeqi.test/chat");
            userTab.bringToFront();
            userTab.waitForTimeout(300);
            assertEquals("visible", userTab.evaluate("() => document.visibilityState"),
                    "前提：用户正在查看的标签页应为前台可见状态");

            PlaywrightManager pm = new PlaywrightManager();
            ReflectionTestUtils.setField(pm, "playwright", playwright);
            ReflectionTestUtils.setField(pm, "context", context);
            ReflectionTestUtils.setField(pm, "bossPage", userTab);
            ReflectionTestUtils.setField(pm, "browserClosed", false);
            @SuppressWarnings("unchecked")
            Set<String> initialized = (Set<String>) ReflectionTestUtils.getField(pm, "initializedPlatforms");
            initialized.add("boss");
            @SuppressWarnings("unchecked")
            Map<String, Boolean> loginStatus = (Map<String, Boolean>) ReflectionTestUtils.getField(pm, "loginStatus");
            loginStatus.put("boss", true);

            // 直接在同线程触发 withTemporaryReadOnlyPage(..., background=true) 验证真实 CDP 后台标签页行为
            String fetched = ReflectionTestUtils.invokeMethod(pm, "withTemporaryReadOnlyPage",
                    "zhilian", (java.util.function.Function<Page, String>) bgPage -> {
                        bgPage.navigate("http://zeqi.test/schedule");
                        Locator tab = bgPage.locator(".scheduletab li a:has-text('被查看')").first();
                        assertTrue(tab.count() > 0, "后台标签页应能找到分栏按钮");
                        boolean visibleInBg = tab.isVisible();
                        System.out.println("[REAL-CDP-CHECK] bgTab tab.isVisible()=" + visibleInBg);
                        if (visibleInBg) {
                            tab.click(new Locator.ClickOptions().setTimeout(3_000));
                        } else {
                            tab.dispatchEvent("click");
                        }
                        bgPage.waitForTimeout(400);
                        return bgPage.locator("#out").textContent();
                    }, true);

            userTab.waitForTimeout(200);
            Object visAfter = userTab.evaluate("() => document.visibilityState");
            Object lostCount = userTab.evaluate("() => window.__visibilityLostCount");
            Object draftVal = userTab.evaluate("() => document.getElementById('draft').value");
            System.out.println("[REAL-CDP-CHECK] userTab visibilityAfter=" + visAfter
                    + ", visibilityLostCount=" + lostCount + ", tabSwitchedClicked=" + tabSwitchedClicked.get()
                    + ", fetched=" + fetched);

            assertEquals("visible", visAfter, "后台同步期间及结束后，用户标签页应全程保持 visible");
            assertEquals(0, ((Number) lostCount).intValue(), "CDP 后台标签页绝不应触发用户标签页失活（visibilitychange）");
            assertEquals("正在和HR沟通薪资", draftVal, "用户聊天草稿应完好无损");
            assertTrue(tabSwitchedClicked.get(), "后台标签页点击分栏应成功触发接口请求");
            assertTrue(fetched != null && fetched.contains("viewed-job-1"), "后台标签页应成功读取数据");
            assertEquals(1, context.pages().size(), "后台临时页用毕应立即关闭，不留残余标签页");

            // 验证 preservePlatformPageOnPlaywrightThread 在 Boss /web/geek/jobs 分栏浏览时也会保留用户标签页并切用独立后台扫描页
            Page fakeBossJobs = userTab;
            context.route("https://www.zhipin.com/web/geek/jobs*", route -> route.fulfill(new Route.FulfillOptions()
                    .setContentType("text/html; charset=utf-8")
                    .setBody("""
                            <html><body>
                              <input id="search-input" type="text" placeholder="搜索职位" />
                              <div class="job-list">Boss Jobs Split View</div>
                              <script>
                                window.__visibilityLostCount = 0;
                                document.addEventListener('visibilitychange', () => {
                                  if (document.visibilityState !== 'visible') window.__visibilityLostCount++;
                                });
                              </script>
                            </body></html>
                            """)));
            fakeBossJobs.navigate("https://www.zhipin.com/web/geek/jobs?query=java");
            fakeBossJobs.waitForTimeout(200);
            Object lostBeforePreserve = fakeBossJobs.evaluate("() => window.__visibilityLostCount || 0");

            Page detached1 = ReflectionTestUtils.invokeMethod(pm, "preservePlatformPageOnPlaywrightThread", "boss");
            assertNotNull(detached1, "定时扫描应创建独立临时后台页");
            assertNotSame(fakeBossJobs, detached1, "Boss /web/geek/jobs 浏览页必须被保留，绝不能被定时扫描直接接管");
            assertSame(fakeBossJobs, ReflectionTestUtils.getField(pm, "bossPage"),
                    "定时扫描绝不应覆盖主平台页引用，避免用户原页脱管");
            assertEquals("visible", fakeBossJobs.evaluate("() => document.visibilityState"),
                    "新建后台扫描页绝不应切走用户正在浏览的 Boss 岗位列表页");
            detached1.navigate("http://zeqi.test/schedule");
            detached1.waitForTimeout(150);
            assertEquals("visible", fakeBossJobs.evaluate("() => document.visibilityState"),
                    "后台扫描页导航期间用户页仍应全程保持前台可见");
            assertEquals(0, ((Number) fakeBossJobs.evaluate("() => window.__visibilityLostCount")).intValue(),
                    "Boss /web/geek/jobs 在后台扫描页创建与导航前后绝不能触发 visibilitychange");

            // 正常扫描结束后释放临时后台页：立即关闭且不留僵尸后台页供用户误切入，原用户页完好无损
            ReflectionTestUtils.invokeMethod(pm, "releaseScheduledBackgroundScanPageOnPlaywrightThread", "boss", detached1);
            assertTrue(detached1.isClosed(), "定时扫描正常结束后应关闭临时后台页");
            assertFalse(fakeBossJobs.isClosed(), "释放后台临时页绝不能影响用户正在浏览的主页");
            assertEquals(1, context.pages().size(), "扫描结束后应不残留多余后台标签页");
            assertEquals("visible", fakeBossJobs.evaluate("() => document.visibilityState"));
            assertEquals(0, ((Number) fakeBossJobs.evaluate("() => window.__visibilityLostCount")).intValue());

            // 若误将主平台页传入释放方法，双保险绝不误关用户主页
            ReflectionTestUtils.invokeMethod(pm, "releaseScheduledBackgroundScanPageOnPlaywrightThread", "boss", fakeBossJobs);
            assertFalse(fakeBossJobs.isClosed(), "双保险绝不能误关当前平台主标签页");

            // P2-2 回归：扫描器自己往临时后台页的 <input> 搜索框填写关键词后，任务结束必须正常关闭，绝不能泄漏僵尸标签页；
            // 仅当页内存在用户聊天草稿框（textarea/contentEditable）或切到交互页时才保留。
            Page scannerInputTab = ReflectionTestUtils.invokeMethod(pm, "preservePlatformPageOnPlaywrightThread", "boss");
            assertNotNull(scannerInputTab);
            scannerInputTab.navigate("https://www.zhipin.com/web/geek/jobs?query=rust");
            scannerInputTab.waitForTimeout(150);
            scannerInputTab.evaluate("""
                () => {
                  const inp = document.getElementById('search-input');
                  inp.value = 'Rust 后端';
                  inp.focus();
                }
                """);
            ReflectionTestUtils.invokeMethod(pm, "releaseScheduledBackgroundScanPageOnPlaywrightThread", "boss", scannerInputTab);
            assertTrue(scannerInputTab.isClosed(), "扫描器自身填写的 <input> 搜索词绝不能阻止临时后台页关闭（防止标签页泄漏）");

            Page chatDraftTab = ReflectionTestUtils.invokeMethod(pm, "preservePlatformPageOnPlaywrightThread", "boss");
            assertNotNull(chatDraftTab);
            chatDraftTab.navigate("https://www.zhipin.com/web/geek/jobs?query=draft");
            chatDraftTab.waitForTimeout(150);
            chatDraftTab.evaluate("""
                () => {
                  const ta = document.createElement('textarea');
                  ta.id = 'draft-box';
                  ta.value = '用户正在写聊天草稿';
                  document.body.appendChild(ta);
                  ta.focus();
                }
                """);
            ReflectionTestUtils.invokeMethod(pm, "releaseScheduledBackgroundScanPageOnPlaywrightThread", "boss", chatDraftTab);
            assertFalse(chatDraftTab.isClosed(), "用户正在编辑 textarea 聊天草稿时应保留该页");
            chatDraftTab.evaluate("() => { const ta = document.getElementById('draft-box'); ta.value = ''; ta.blur(); }");
            ReflectionTestUtils.invokeMethod(pm, "releaseScheduledBackgroundScanPageOnPlaywrightThread", "boss", chatDraftTab);
            assertTrue(chatDraftTab.isClosed(), "清空草稿后临时后台页应能正常关闭");

            // 验证搜索框 <input type="text"> 正在输入关键词时也能被识别为用户活跃
            fakeBossJobs.evaluate("""
                () => {
                  const inp = document.getElementById('search-input');
                  inp.value = '高级后端';
                  inp.focus();
                }
                """);
            Boolean typingInputActive = ReflectionTestUtils.invokeMethod(pm, "probeAnyPageFocusedOnPlaywrightThread");
            assertEquals(Boolean.TRUE, typingInputActive, "用户在招聘页搜索框输入关键词时应判定为用户活跃");
            fakeBossJobs.evaluate("() => { const inp = document.getElementById('search-input'); inp.value = ''; inp.blur(); }");
            assertEquals(Boolean.FALSE, ReflectionTestUtils.invokeMethod(pm, "probeAnyPageFocusedOnPlaywrightThread"));

            // 验证 preservePlatformPageIfUserBrowsing 在 /web/geek/chat 下保留用户标签页并另建后台扫描页
            Page fakeBossChat = userTab;
            context.route("https://www.zhipin.com/web/geek/chat", route -> route.fulfill(new Route.FulfillOptions()
                    .setContentType("text/html; charset=utf-8")
                    .setBody("<html><body>Boss Chat Page</body></html>")));
            fakeBossChat.navigate("https://www.zhipin.com/web/geek/chat");
            fakeBossChat.waitForTimeout(200);

            Page detached = ReflectionTestUtils.invokeMethod(pm, "createBackgroundTabOrFallback", "boss定时监控独立页");
            assertNotNull(detached);
            assertNotSame(fakeBossChat, detached);
            assertEquals("visible", fakeBossChat.evaluate("() => document.visibilityState"),
                    "新建后台监控页也不应切走用户聊天页");
            detached.close();
            assertEquals(lostBeforePreserve, fakeBossChat.evaluate("() => window.__visibilityLostCount || 0"));

            // 真实并发竞态：在 createBackgroundTabOrFallback 创建后台目标的同一时间窗口内，页面并发 window.open 新标签页，
            // 验证严格按 CDP targetId 匹配，绝不误接管或关闭用户并发新开的标签页
            List<Page> concurrentUserPopups = java.util.Collections.synchronizedList(new ArrayList<>());
            java.util.concurrent.atomic.AtomicBoolean spawnedRace = new java.util.concurrent.atomic.AtomicBoolean(false);
            java.util.function.Consumer<Page> raceHook = p -> {
                if (spawnedRace.compareAndSet(false, true)) {
                    try {
                        Page userConcurrent = context.newPage();
                        concurrentUserPopups.add(userConcurrent);
                    } catch (Exception ignored) {
                    }
                }
            };
            context.onPage(raceHook);
            Page strictlyMatchedBg;
            try {
                strictlyMatchedBg = ReflectionTestUtils.invokeMethod(pm, "createBackgroundTabOrFallback", "真实并发归属校验后台页");
            } finally {
                context.offPage(raceHook);
            }
            assertNotNull(strictlyMatchedBg);
            assertNotSame(fakeBossChat, strictlyMatchedBg);
            assertFalse(concurrentUserPopups.isEmpty(), "并发钩子应已在同一窗口内打开用户竞争标签页");
            Page concurrentUserTab = concurrentUserPopups.getFirst();
            assertNotSame(concurrentUserTab, strictlyMatchedBg, "后台标签页绝不能误接管并发新开的用户标签页");
            strictlyMatchedBg.close();
            assertFalse(concurrentUserTab.isClosed(), "关闭后台任务页后，并发新开的用户标签页必须完好保留");
            concurrentUserTab.close();

            // 验证 probeAnyPageFocusedOnPlaywrightThread 不会受 Playwright focus 模拟与 userGesture=true 误导
            Boolean idleActive = ReflectionTestUtils.invokeMethod(pm, "probeAnyPageFocusedOnPlaywrightThread");
            assertEquals(Boolean.FALSE, idleActive, "受控浏览器无正在编辑草稿时，不应误判为用户活跃（防止后台同步永久顺延）");
            fakeBossChat.evaluate("""
                () => {
                  const box = document.createElement('div');
                  box.id = 'chat-input';
                  box.contentEditable = 'true';
                  box.innerText = '您好，请问薪资范围是多少';
                  document.body.appendChild(box);
                  box.focus();
                }
                """);
            Boolean editingActive = ReflectionTestUtils.invokeMethod(pm, "probeAnyPageFocusedOnPlaywrightThread");
            assertEquals(Boolean.TRUE, editingActive, "用户在聊天框中正在编辑未发送草稿时，应判定为用户活跃并暂缓打扰");
            fakeBossChat.evaluate("() => { const b = document.getElementById('chat-input'); if (b) b.innerText = ''; }");
            Boolean clearedActive = ReflectionTestUtils.invokeMethod(pm, "probeAnyPageFocusedOnPlaywrightThread");
            assertEquals(Boolean.FALSE, clearedActive, "清空或发出草稿后，应立即恢复为非活跃状态");

            // 验证 Boss 零开页只读快路径（tryFetchBossCommInPlace）：严格校验真实 .json 接口路径，不新建标签页、零跳转、零打断
            context.route("https://www.zhipin.com/wapi/zprelation/friend/getGeekFriendList.json*", route -> route.fulfill(
                    new Route.FulfillOptions()
                            .setContentType("application/json; charset=utf-8")
                            .setBody("""
                                    {"code":0,"zpData":{"friendList":[{
                                      "encryptJobId":"job999","encryptBossId":"boss888","uid":888,
                                      "brandName":"栖木科技","jobName":"资深后端","salaryDesc":"25-35K",
                                      "name":"王女士","title":"HRBP","unreadMsgCount":1,
                                      "lastMessageInfo":{"showText":"方便发份简历吗？","fromId":888,"msgTime":1797528000000,"type":1}
                                    }]}}
                                    """)));
            context.route("https://www.zhipin.com/wapi/zprelation/friend/geekFilterByLabel*", route -> route.fulfill(
                    new Route.FulfillOptions()
                            .setContentType("application/json; charset=utf-8")
                            .setBody("{\"code\":0,\"zpData\":{\"friendList\":[]}}")));
            var fetcher = new com.zeqi.worker.comm.PlaywrightPlatformCommFetcher(pm);
            var batch = ReflectionTestUtils.invokeMethod(fetcher, "tryFetchBossCommInPlace", fakeBossChat);
            assertNotNull(batch, "Boss 零开页快路径应直接命中并解析返回");
            com.zeqi.application.scoring.service.PlatformCommFetcher.FetchedCommBatch parsed =
                    (com.zeqi.application.scoring.service.PlatformCommFetcher.FetchedCommBatch) batch;
            assertEquals("SUCCESS", parsed.status());
            assertEquals(1, parsed.items().size());
            assertEquals("栖木科技", parsed.items().getFirst().companyName());
            assertEquals(1, context.pages().size(), "零开页快路径绝不应创建任何新标签页");
            assertEquals("visible", fakeBossChat.evaluate("() => document.visibilityState"));
        } finally {
            context.close();
        }
    }

    @Test
    void bossRealDomHandlesStoppedHiringAndPopupImageResume(@TempDir Path tempDir) throws Exception {
        BrowserContext context = launchRealPersistentContext(tempDir.resolve("profile-boss-dom"), true);
        try {
            Page listing = context.pages().isEmpty() ? context.newPage() : context.pages().getFirst();
            // 写一张最小合法 1x1 PNG 作为真实图片简历文件
            Path pngFile = tempDir.resolve("resume-demo.png");
            byte[] tinyPng = Base64.getDecoder().decode(
                    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=");
            Files.write(pngFile, tinyPng);

            BossService bossService = mock(BossService.class);
            BossResumeImageService imgService = mock(BossResumeImageService.class);
            when(imgService.getCurrentImagePath()).thenReturn(Optional.of(pngFile));

            context.route("https://www.zhipin.com/**", route -> {
                String url = route.request().url();
                if (url.contains("/job_detail/stopped.html")) {
                    route.fulfill(new Route.FulfillOptions()
                            .setContentType("text/html; charset=utf-8")
                            .setBody("""
                                    <html><body>
                                      <div class="job-banner"><span class="job-status">该职位已停止招聘</span></div>
                                      <div class="job-op"><a class="btn-startchat">停止招聘</a></div>
                                    </body></html>
                                    """));
                } else if (url.contains("/job_detail/lightweight.html")) {
                    route.fulfill(new Route.FulfillOptions()
                            .setContentType("text/html; charset=utf-8")
                            .setBody("""
                                    <html><body>
                                      <div class="job-op"><a id="chatBtn" class="btn-startchat" href="javascript:;">立即沟通</a></div>
                                      <div id="overlay"></div>
                                      <div id="modal"></div>
                                      <script>
                                        const btn = document.getElementById('chatBtn');
                                        btn.addEventListener('click', () => {
                                          if (btn.textContent.trim() === '立即沟通') {
                                            document.getElementById('overlay').innerHTML = `
                                              <div class="mini-chat">
                                                <i class="icon-close" onclick="document.getElementById('overlay').innerHTML=''">X</i>
                                                <textarea class="input-area"></textarea>
                                                <ul class="chat-record"></ul>
                                                <button class="btn-send" onclick="document.getElementById('chatBtn').textContent='继续沟通';
                                                  const li=document.createElement('li'); li.className='message-item item-myself';
                                                  const msg=document.createElement('span'); msg.className='message-content';
                                                  msg.textContent=document.querySelector('textarea.input-area').value; li.appendChild(msg);
                                                  const state=document.createElement('span'); state.className='status-delivery'; state.textContent='送达';
                                                  li.appendChild(state); document.querySelector('ul.chat-record').appendChild(li)">发送</button>
                                              </div>`;
                                          } else {
                                            document.getElementById('modal').innerHTML = `
                                              <div class="greet-boss-dialog">
                                                <div class="greet-boss-footer">
                                                  <a class="default-btn cancel-btn">留在此页</a>
                                                  <a class="default-btn sure-btn" onclick="document.getElementById('modal').innerHTML=''; window.open('/web/geek/chat?id=1','_blank')">继续沟通</a>
                                                </div>
                                              </div>`;
                                          }
                                        });
                                      </script>
                                    </body></html>
                                    """));
                } else if (url.contains("/web/geek/chat-slow-history-2600")) {
                    route.fulfill(new Route.FulfillOptions()
                            .setContentType("text/html; charset=utf-8")
                            .setBody("""
                                    <html><body>
                                      <div class="chat-message"><ul class="im-list"></ul></div>
                                      <div class="btn-sendimg" aria-label="发送图片">
                                        <input id="imgInput" type="file" style="display:none" accept="image/png,image/jpeg" />
                                      </div>
                                      <script>
                                        // 模拟慢网络：空列表已挂载但 2.6 秒后才加载出 1 张带签名参数的远端历史图片，本次并未上传
                                        setTimeout(() => {
                                          const li = document.createElement('li');
                                          li.className = 'message-item item-myself';
                                          li.innerHTML = '<div class="message-content"><img src="https://fixture.invalid/old.png?token=syntheticMarker" /></div><span class="message-status">已读</span>';
                                          document.querySelector('.chat-message .im-list').appendChild(li);
                                        }, 2600);
                                      </script>
                                    </body></html>
                                    """));
                } else if (url.contains("/web/geek/chat-delayed-history")) {
                    route.fulfill(new Route.FulfillOptions()
                            .setContentType("text/html; charset=utf-8")
                            .setBody("""
                                    <html><body>
                                      <div class="chat-message"><ul class="im-list"></ul></div>
                                      <div class="btn-sendimg" aria-label="发送图片">
                                        <input id="imgInput" type="file" style="display:none" accept="image/png,image/jpeg" />
                                      </div>
                                      <script>
                                        // 模拟选择文件完全没有触发图片上传，但 900ms 后聊天历史异步回填了一张历史图片
                                        setTimeout(() => {
                                          const li = document.createElement('li');
                                          li.className = 'message-item item-myself';
                                          li.setAttribute('data-mid', 'hist-img-001');
                                          li.innerHTML = '<div class="message-content"><img src="data:image/png;base64,OLDHIST=" /></div><span class="message-status">已读</span>';
                                          document.querySelector('.chat-message .im-list').appendChild(li);
                                        }, 900);
                                      </script>
                                    </body></html>
                                    """));
                } else if (url.contains("/wapi/zpupload/image/upload")) {
                    route.fulfill(new Route.FulfillOptions()
                            .setStatus(200)
                            .setContentType("application/json; charset=utf-8")
                            .setBody("{\"code\":0,\"zpData\":{\"url\":\"https://img.bosszhipin.com/demo-resume.png\"}}"));
                } else if (url.contains("/wapi/zpchat/custom-bin-push") || url.contains("/wapi/zpchat/save-settings") || url.contains("/wapi/zpchat/sync-proto")) {
                    route.fulfill(new Route.FulfillOptions()
                            .setStatus(200)
                            .setContentType("application/json; charset=utf-8")
                            .setBody("{\"ok\":true}"));
                } else if (url.contains("/web/geek/chat-hidden-delivered-status")) {
                    route.fulfill(new Route.FulfillOptions()
                            .setContentType("text/html; charset=utf-8")
                            .setBody("""
                                    <html><body>
                                      <div class="chat-message"><ul class="im-list">
                                        <li class="message-item item-myself" data-mid="text-h1">
                                          <div class="message-content"><p class="text">您好，沟通一下岗位</p></div>
                                          <span class="read-tag">送达</span>
                                        </li>
                                        <li class="message-item item-myself" data-mid="hist-hidden-1">
                                          <div class="message-content"><img src="https://img.bosszhipin.com/old-resume.png" /></div>
                                          <span class="message-status" style="display:none">送达</span>
                                          <span class="read-status">已读</span>
                                        </li>
                                      </ul></div>
                                    </body></html>
                                    """));
                } else if (url.contains("/web/geek/chat-delivered-then-fail-2600")) {
                    route.fulfill(new Route.FulfillOptions()
                            .setContentType("text/html; charset=utf-8")
                            .setBody("""
                                    <html><body>
                                      <div class="chat-message"><ul class="im-list">
                                        <li class="message-item item-myself" data-mid="text-f1">
                                          <div class="message-content"><p class="text">您好，附图片简历</p></div>
                                          <span class="read-tag">送达</span>
                                        </li>
                                      </ul></div>
                                      <div class="btn-sendimg" aria-label="发送图片">
                                        <input id="imgInput" type="file" style="display:none" accept="image/png,image/jpeg" />
                                      </div>
                                      <script>
                                        // 真实上传 PNG 魔数数据后 0.1s 先显示送达，2.6s 后转为发送失败（检验必须真实稳定满 3 秒，不能在 ~2.0s 误判 SENT）
                                        document.getElementById('imgInput').addEventListener('change', (e) => {
                                          if (e.target.files && e.target.files.length > 0) {
                                            const pngBytes = new Uint8Array([0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 13]);
                                            fetch('/wapi/zpchat/custom-bin-push', {
                                              method: 'POST',
                                              headers: { 'Content-Type': 'application/x-custom-bin' },
                                              body: pngBytes
                                            }).then(() => {
                                              setTimeout(() => {
                                                const li = document.createElement('li');
                                                li.className = 'message-item item-myself';
                                                li.setAttribute('data-mid', 'srv-fail-2600');
                                                li.innerHTML = '<div class="message-content"><img src="https://img.bosszhipin.com/fail-2600.png" /></div><span class="read-tag">送达</span>';
                                                document.querySelector('.chat-message .im-list').appendChild(li);
                                                setTimeout(() => {
                                                  li.classList.add('message-fail');
                                                  li.querySelector('.read-tag').textContent = '发送失败';
                                                }, 2500);
                                              }, 100);
                                            });
                                          }
                                        });
                                      </script>
                                    </body></html>
                                    """));
                } else if (url.contains("/web/geek/chat-custom-payload-hidden-fail")) {
                    route.fulfill(new Route.FulfillOptions()
                            .setContentType("text/html; charset=utf-8")
                            .setBody("""
                                    <html><body>
                                      <div class="chat-message"><ul class="im-list">
                                        <li class="message-item item-myself" data-mid="text-1">
                                          <div class="message-content"><p class="text">想问下岗位现在还在招吗？</p></div>
                                          <span class="read-tag">送达</span>
                                        </li>
                                      </ul></div>
                                      <div class="btn-sendimg" aria-label="发送图片">
                                        <input id="imgInput" type="file" style="display:none" accept="image/png,image/jpeg" />
                                      </div>
                                      <script>
                                        // 模拟真实 Boss 陌生上传路径（携带真实 PNG 文件头），无 blob 预览，且同时挂有隐藏的「发送失败」预挂载节点与可见「送达」
                                        document.getElementById('imgInput').addEventListener('change', (e) => {
                                          if (e.target.files && e.target.files.length > 0) {
                                            const pngBytes = new Uint8Array([0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 13]);
                                            fetch('/wapi/zpchat/custom-bin-push', {
                                              method: 'POST',
                                              headers: { 'Content-Type': 'application/x-custom-bin' },
                                              body: pngBytes
                                            }).then(() => {
                                              setTimeout(() => {
                                                const li = document.createElement('li');
                                                li.className = 'message-item item-myself';
                                                li.setAttribute('data-mid', 'srv-img-2');
                                                li.innerHTML = '<div class="message-content"><img src="https://img.bosszhipin.com/chat-direct-delivered.png" /></div>'
                                                  + '<span hidden class="send-fail">发送失败</span>'
                                                  + '<span style="display:none" class="uploading">上传中</span>'
                                                  + '<span class="read-tag">送达</span>';
                                                document.querySelector('.chat-message .im-list').appendChild(li);
                                              }, 200);
                                            });
                                          }
                                        });
                                      </script>
                                    </body></html>
                                    """));
                } else if (url.contains("/web/geek/chat-hist-delivered-no-upload-1500")) {
                    route.fulfill(new Route.FulfillOptions()
                            .setContentType("text/html; charset=utf-8")
                            .setBody("""
                                    <html><body>
                                      <div class="chat-message"><ul class="im-list">
                                        <li class="message-item item-myself" data-mid="text-only-1">
                                          <div class="message-content"><p class="text">您好，请问这个岗位还在招吗？</p></div>
                                          <span class="read-tag">送达</span>
                                        </li>
                                      </ul></div>
                                      <div class="btn-sendimg" aria-label="发送图片">
                                        <input id="imgInput" type="file" style="display:none" accept="image/png,image/jpeg" />
                                      </div>
                                      <script>
                                        // 复检员 P1 精确反例：页面已有本人文字，选图后无真实图片上传，仅触发 5KB+ 普通 JSON 保存设置请求与 2KB 普通二进制业务请求，
                                        // 1.5s 后异步展示一张带可见「送达」的历史图片 -> 绝不能误判为 SENT
                                        document.getElementById('imgInput').addEventListener('change', (e) => {
                                          if (e.target.files && e.target.files.length > 0) {
                                            fetch('/wapi/zpchat/save-settings', {
                                              method: 'POST',
                                              headers: { 'Content-Type': 'application/json' },
                                              body: JSON.stringify({ note: 'plain-user-settings-'.repeat(260) })
                                            });
                                            fetch('/wapi/zpchat/sync-proto', {
                                              method: 'POST',
                                              headers: { 'Content-Type': 'application/x-protobuf' },
                                              body: new Uint8Array(2048)
                                            });
                                          }
                                        });
                                        setTimeout(() => {
                                          const li = document.createElement('li');
                                          li.className = 'message-item item-myself';
                                          li.setAttribute('data-mid', 'hist-async-1500');
                                          li.innerHTML = '<div class="message-content"><img src="https://img.bosszhipin.com/hist-async-1500.png" /></div><span class="read-tag">送达</span>';
                                          document.querySelector('.chat-message .im-list').appendChild(li);
                                        }, 1500);
                                      </script>
                                    </body></html>
                                    """));
                } else if (url.contains("/web/geek/chat-blob-to-remote")) {
                    route.fulfill(new Route.FulfillOptions()
                            .setContentType("text/html; charset=utf-8")
                            .setBody("""
                                    <html><body>
                                      <div class="chat-message"><ul class="im-list"></ul></div>
                                      <div class="btn-sendimg" aria-label="发送图片">
                                        <input id="imgInput" type="file" style="display:none" accept="image/png,image/jpeg" />
                                      </div>
                                      <script>
                                        // 模拟真实极速/非标准通道上传：0s 渲染本地 blob: 预览，1.3s 替换为平台远端图片 URL
                                        document.getElementById('imgInput').addEventListener('change', (e) => {
                                          if (e.target.files && e.target.files.length > 0) {
                                            const blobUrl = URL.createObjectURL(e.target.files[0]);
                                            const li = document.createElement('li');
                                            li.className = 'message-item item-myself';
                                            li.innerHTML = '<div class="message-content"><img src="' + blobUrl + '" /></div><span class="message-status"></span>';
                                            document.querySelector('.chat-message .im-list').appendChild(li);
                                            setTimeout(() => {
                                              li.querySelector('img').setAttribute('src', 'https://img.bosszhipin.com/chat-ok-demo.png');
                                              li.querySelector('.message-status').textContent = '送达';
                                            }, 1300);
                                          }
                                        });
                                      </script>
                                    </body></html>
                                    """));
                } else if (url.contains("/web/geek/chat-local-preview-fail-4200")) {
                    route.fulfill(new Route.FulfillOptions()
                            .setContentType("text/html; charset=utf-8")
                            .setBody("""
                                    <html><body>
                                      <div class="chat-message"><ul class="im-list"></ul></div>
                                      <div class="btn-sendimg" aria-label="发送图片">
                                        <input id="imgInput" type="file" style="display:none" accept="image/png,image/jpeg" />
                                      </div>
                                      <script>
                                        // 模拟慢上传/未发出上传：0s 立刻渲染本地 blob: 预览且无 sending 类，4.2s 才标红发送失败
                                        document.getElementById('imgInput').addEventListener('change', (e) => {
                                          if (e.target.files && e.target.files.length > 0) {
                                            const blobUrl = URL.createObjectURL(e.target.files[0]);
                                            const li = document.createElement('li');
                                            li.className = 'message-item item-myself';
                                            li.innerHTML = '<div class="message-content"><img src="' + blobUrl + '" /></div><span class="message-status"></span>';
                                            document.querySelector('.chat-message .im-list').appendChild(li);
                                            setTimeout(() => {
                                              li.classList.add('message-fail');
                                              li.querySelector('.message-status').textContent = '发送失败';
                                            }, 4200);
                                          }
                                        });
                                      </script>
                                    </body></html>
                                    """));
                } else if (url.contains("/web/geek/chat")) {
                    route.fulfill(new Route.FulfillOptions()
                            .setContentType("text/html; charset=utf-8")
                            .setBody("""
                                    <html><body>
                                      <div class="chat-message"><ul class="im-list"></ul></div>
                                      <div class="btn-sendimg" aria-label="发送图片">
                                        <input id="imgInput" type="file" style="display:none" accept="image/png,image/jpeg" />
                                      </div>
                                      <script>
                                        document.getElementById('imgInput').addEventListener('change', (e) => {
                                          if (e.target.files && e.target.files.length > 0) {
                                            const fd = new FormData();
                                            fd.append('file', e.target.files[0]);
                                            fetch('/wapi/zpupload/image/upload', { method: 'POST', body: fd })
                                              .then(() => {
                                                const li = document.createElement('li');
                                                li.className = 'message-item item-myself';
                                                li.innerHTML = '<div class="message-content"><img src="https://img.bosszhipin.com/demo-resume.png" /></div><span class="message-status">已送达</span>';
                                                document.querySelector('.chat-message .im-list').appendChild(li);
                                              });
                                          }
                                        });
                                      </script>
                                    </body></html>
                                    """));
                } else if (url.contains("/job_detail/hidden-closed.html")) {
                    route.fulfill(new Route.FulfillOptions()
                            .setContentType("text/html; charset=utf-8")
                            .setBody("""
                                    <html><body>
                                      <span class="job-status" style="display:none">该职位已停止招聘</span>
                                      <div class="job-op"><a id="chatBtn" class="btn-startchat" href="javascript:;">立即沟通</a></div>
                                    </body></html>
                                    """));
                } else if (url.contains("/job_detail/post-click-closed.html")) {
                    route.fulfill(new Route.FulfillOptions()
                            .setContentType("text/html; charset=utf-8")
                            .setBody("""
                                    <html><body>
                                      <div class="job-op"><a id="chatBtn" class="btn-startchat" href="javascript:;">立即沟通</a></div>
                                      <div id="modal"></div>
                                      <script>
                                        document.getElementById('chatBtn').addEventListener('click', () => {
                                          document.getElementById('modal').innerHTML =
                                            '<div class="boss-dialog"><div class="dialog-con">该职位已停止招聘，暂无法沟通</div></div>';
                                        });
                                      </script>
                                    </body></html>
                                    """));
                } else if (url.contains("/job_detail/no-img-btn.html")) {
                    route.fulfill(new Route.FulfillOptions()
                            .setContentType("text/html; charset=utf-8")
                            .setBody("""
                                    <html><body>
                                      <div class="job-op"><a id="chatBtn" class="btn-startchat" href="javascript:;" onclick="document.getElementById('panel').innerHTML='<textarea class=input-area></textarea><button class=btn-send>发送</button>'">立即沟通</a></div>
                                      <div id="panel"></div>
                                    </body></html>
                                    """));
                } else {
                    route.fulfill(new Route.FulfillOptions().setStatus(200).setBody("ok"));
                }
            });

            Boss boss = new Boss(bossService, null, imgService);
            BossConfig cfg = new BossConfig();
            cfg.setSayHi("您好，期待交流");
            cfg.setSendImgResume(true);
            boss.setConfig(cfg);
            boss.setPage(listing);

            // 1. 停招岗位自动识别与标记已关闭
            BossJobDataEntity stoppedJob = new BossJobDataEntity();
            stoppedJob.setId(101L);
            stoppedJob.setEncryptId("stopped");
            stoppedJob.setJobUrl("https://www.zhipin.com/job_detail/stopped.html");
            stoppedJob.setCompanyName("停招科技");
            stoppedJob.setJobName("后端开发");
            Boss.SingleDeliverResult stoppedRes = boss.deliverSingleJobWithResult(stoppedJob, "您好", true, false, null, null, null);
            assertFalse(stoppedRes.success());
            assertTrue(stoppedRes.jobClosed());
            assertTrue(stoppedRes.skipped());
            assertEquals(DeliveryBlock.NONE, stoppedRes.block());
            verify(bossService).markBossJobClosedWithoutTouchingUpdatedAt(101L);

            // 2. 简化打招呼层 -> 关层点继续沟通 -> 二次确认框 -> 新弹窗聊天页上传图片简历并确认送达
            BossJobDataEntity imgJob = new BossJobDataEntity();
            imgJob.setId(102L);
            imgJob.setEncryptId("lightweight");
            imgJob.setJobUrl("https://www.zhipin.com/job_detail/lightweight.html");
            imgJob.setCompanyName("栖木科技");
            imgJob.setJobName("高级产品经理");
            Boss.SingleDeliverResult imgRes = boss.deliverSingleJobWithResult(imgJob, "您好，附件发图简", true, false, null, null, null);
            assertTrue(imgRes.success(), "文字打招呼应成功");
            assertEquals(Boss.ImageResumeOutcome.SENT, imgRes.imageResumeOutcome(),
                    "通过二次确认框+弹窗进入完整聊天页后，图片简历应确认发送成功");
            assertEquals(1, context.pages().size(), "详情页与弹窗聊天页用毕均应关闭");

            // 3. 隐藏的停招 DOM 节点 + 可见的「立即沟通」按钮 -> 绝不能误判停招
            Page hiddenClosedPage = context.newPage();
            try {
                hiddenClosedPage.navigate("https://www.zhipin.com/job_detail/hidden-closed.html");
                hiddenClosedPage.waitForTimeout(150);
                assertFalse(Boss.detectClosedJob(hiddenClosedPage), "隐藏的停招文案加上可见沟通按钮，绝不能误判岗位停招");
            } finally {
                hiddenClosedPage.close();
            }

            // 4. 点击「立即沟通」后才弹出停招提示 -> 应在数秒内快速识别并标为已关闭（不等满 20s 超时）
            when(bossService.markBossJobClosedWithoutTouchingUpdatedAt(103L)).thenReturn(true);
            BossJobDataEntity postClickClosedJob = new BossJobDataEntity();
            postClickClosedJob.setId(103L);
            postClickClosedJob.setEncryptId("postclick");
            postClickClosedJob.setJobUrl("https://www.zhipin.com/job_detail/post-click-closed.html");
            postClickClosedJob.setCompanyName("延迟停招科技");
            postClickClosedJob.setJobName("前端开发");
            long t0 = System.currentTimeMillis();
            Boss.SingleDeliverResult postClickRes = boss.deliverSingleJobWithResult(
                    postClickClosedJob, "您好", false, false, null, null, null);
            long elapsedMs = System.currentTimeMillis() - t0;
            assertFalse(postClickRes.success());
            assertTrue(postClickRes.jobClosed(), "点击沟通后弹出的停招提示必须被识别为停招");
            assertTrue(postClickRes.skipped());
            assertTrue(elapsedMs < 8_000, "点击后停招应快速识别而无需等满 20s 超时，实际耗时 " + elapsedMs + "ms");
            verify(bossService).markBossJobClosedWithoutTouchingUpdatedAt(103L);

            // 5. 历史聊天图片延迟 900ms 加载且本次未实际发图 -> 绝不能误判 SENT
            Page delayedHistChat = context.newPage();
            try {
                delayedHistChat.navigate("https://www.zhipin.com/web/geek/chat-delayed-history");
                delayedHistChat.waitForSelector("#imgInput", new Page.WaitForSelectorOptions()
                        .setState(com.microsoft.playwright.options.WaitForSelectorState.ATTACHED));
                // 直接走真实 waitForChatHistoryBaseline + setInputFiles，然后缩短等待窗口断言结果不是 SENT
                Boss.ImageResumeOutcome delayedOutcome;
                Object beforeBaseline = ReflectionTestUtils.invokeMethod(boss, "waitForChatHistoryBaseline", delayedHistChat);
                org.json.JSONObject baselineJson = (org.json.JSONObject) beforeBaseline;
                assertEquals(1, baselineJson.optInt("imageCount", 0),
                        "waitForChatHistoryBaseline 应将 900ms 后到达的历史聊天图片吸收进上传前基线");
                Set<String> keys = ReflectionTestUtils.invokeMethod(Boss.class, "extractImageKeys", baselineJson);
                assertNotNull(keys);
                assertEquals(1, keys.size(), "基线应记录哈希后的历史图片消息指纹");
                assertFalse(keys.iterator().next().contains("hist-img-001"), "指纹必须已做不可逆哈希，不得回传原始消息 ID");
                // 验证在完全没有新图发送的情况下，历史图不会被判定为新尾部图片
                org.json.JSONObject afterRead = ReflectionTestUtils.invokeMethod(boss, "readOwnImageMessageState", delayedHistChat);
                Boolean isNew = ReflectionTestUtils.invokeMethod(Boss.class, "isCandidateNewTailImage",
                        baselineJson, keys, afterRead, false, false);
                assertEquals(Boolean.FALSE, isNew, "900ms 延迟加载的历史图片绝不能被判定为本次新发送成功");
            } finally {
                delayedHistChat.close();
            }

            // 6. 慢网络 2.6 秒后空聊天容器才加载出带 token 的远端历史图片 -> 既不得误判 SENT，也不得在状态/日志中泄露原始 URL 与 token
            Page slowHistChat = context.newPage();
            try {
                slowHistChat.navigate("https://www.zhipin.com/web/geek/chat-slow-history-2600");
                slowHistChat.waitForSelector("#imgInput", new Page.WaitForSelectorOptions()
                        .setState(com.microsoft.playwright.options.WaitForSelectorState.ATTACHED));
                org.json.JSONObject emptyBaseline = ReflectionTestUtils.invokeMethod(boss, "waitForChatHistoryBaseline", slowHistChat);
                assertEquals(0, emptyBaseline.optInt("imageCount", 0), "2.6s 慢加载在 1.5s 基线窗口内尚未到达");
                Set<String> emptyKeys = ReflectionTestUtils.invokeMethod(Boss.class, "extractImageKeys", emptyBaseline);
                slowHistChat.waitForTimeout(1_400);
                org.json.JSONObject slowAfter = ReflectionTestUtils.invokeMethod(boss, "readOwnImageMessageState", slowHistChat);
                assertEquals(1, slowAfter.optInt("imageCount", 0), "2.6s 后历史图片已渲染");
                // P1-2：页面回传状态与脱敏日志摘要绝不得包含原始 URL 或 token 参数
                assertFalse(slowAfter.toString().contains("fixture.invalid"), "回传状态不得包含原始图片域名");
                assertFalse(slowAfter.toString().contains("syntheticMarker"), "回传状态不得包含签名 token");
                String sanitizedLog = Boss.formatSanitizedImageStateForLog(slowAfter);
                assertFalse(sanitizedLog.contains("fixture.invalid") || sanitizedLog.contains("syntheticMarker")
                        || sanitizedLog.contains("imageKeys"), "脱敏日志不得包含 URL/token/imageKeys");
                // P1-1：无上传请求、无上传态、无本人前置文字消息、非本地预览 -> 拒判为新发
                Boolean slowIsNewWithoutUpload = ReflectionTestUtils.invokeMethod(Boss.class, "isCandidateNewTailImage",
                        emptyBaseline, emptyKeys, slowAfter, false, false);
                assertEquals(Boolean.FALSE, slowIsNewWithoutUpload,
                        "空基线下 2.6s 延迟出现的远端孤立历史图片，在无上传证据时绝不能误判为本次发送成功");
                // 边界 1：无关的心跳/埋点 POST 请求绝不能被误认作图片上传证据，只有真实 multipart/image 上传请求才认可
                Request heartbeatReq = mock(Request.class);
                when(heartbeatReq.method()).thenReturn("POST");
                when(heartbeatReq.url()).thenReturn("https://www.zhipin.com/wapi/zpchat/heartbeat?t=123");
                when(heartbeatReq.headers()).thenReturn(Map.of("content-type", "application/json"));
                assertFalse(Boss.isLikelyImageUploadRequest(heartbeatReq), "心跳 POST 请求绝不能被误判为图片上传");

                Request telemetryReq = mock(Request.class);
                when(telemetryReq.method()).thenReturn("POST");
                when(telemetryReq.url()).thenReturn("https://www.zhipin.com/wapi/zpgeek/common/action");
                when(telemetryReq.headers()).thenReturn(Map.of("content-type", "application/json"));
                assertFalse(Boss.isLikelyImageUploadRequest(telemetryReq), "普通业务 JSON POST 绝不能被误判为图片上传");

                Request profileViewReq = mock(Request.class);
                when(profileViewReq.method()).thenReturn("POST");
                when(profileViewReq.url()).thenReturn("https://www.zhipin.com/api/profile/view");
                when(profileViewReq.headers()).thenReturn(Map.of("content-type", "application/json"));
                assertFalse(Boss.isLikelyImageUploadRequest(profileViewReq), "profile 路径绝不能因包含 file 子串误判为图片上传");

                Request bossStatusReq = mock(Request.class);
                when(bossStatusReq.method()).thenReturn("POST");
                when(bossStatusReq.url()).thenReturn("https://www.zhipin.com/wapi/zpgeek/boss/status");
                when(bossStatusReq.headers()).thenReturn(Map.of("content-type", "application/json"));
                assertFalse(Boss.isLikelyImageUploadRequest(bossStatusReq), "boss 路径绝不能因包含 oss 子串误判为图片上传");

                Request realUploadReq = mock(Request.class);
                when(realUploadReq.method()).thenReturn("POST");
                when(realUploadReq.url()).thenReturn("https://www.zhipin.com/wapi/zpupload/image/upload");
                when(realUploadReq.headers()).thenReturn(Map.of("content-type", "multipart/form-data; boundary=----abc"));
                assertTrue(Boss.isLikelyImageUploadRequest(realUploadReq), "multipart 图片上传 POST 必须被准确识别");

                Request camelUploadReq = mock(Request.class);
                when(camelUploadReq.method()).thenReturn("POST");
                when(camelUploadReq.url()).thenReturn("https://www.zhipin.com/wapi/zpchat/uploadImage.json");
                when(camelUploadReq.headers()).thenReturn(Map.of("content-type", "application/json"));
                assertTrue(Boss.isLikelyImageUploadRequest(camelUploadReq), "驼峰命名 uploadImage.json 上传接口应被准确识别");

                Request uploadSingleReq = mock(Request.class);
                when(uploadSingleReq.method()).thenReturn("POST");
                when(uploadSingleReq.url()).thenReturn("https://www.zhipin.com/wapi/zpCommon/file/uploadSingle");
                when(uploadSingleReq.headers()).thenReturn(Map.of("content-type", "application/x-www-form-urlencoded"));
                assertTrue(Boss.isLikelyImageUploadRequest(uploadSingleReq), "Boss 常见 uploadSingle 上传接口应被准确识别");

                Request allHeadersMultipartReq = mock(Request.class);
                when(allHeadersMultipartReq.method()).thenReturn("POST");
                when(allHeadersMultipartReq.url()).thenReturn("https://www.zhipin.com/wapi/zpchat/binary");
                when(allHeadersMultipartReq.headers()).thenReturn(Map.of());
                when(allHeadersMultipartReq.allHeaders()).thenReturn(Map.of("content-type", "multipart/form-data; boundary=----WebKitFormBoundary"));
                assertTrue(Boss.isLikelyImageUploadRequest(allHeadersMultipartReq), "仅在 allHeaders() 可见的 multipart/form-data 必须被准确识别");

                Request ossHostReq = mock(Request.class);
                when(ossHostReq.method()).thenReturn("PUT");
                when(ossHostReq.url()).thenReturn("https://boss-im.oss-cn-beijing.aliyuncs.com/12345/abcd");
                when(ossHostReq.headers()).thenReturn(Map.of());
                assertTrue(Boss.isLikelyImageUploadRequest(ossHostReq), "对象存储直传域名 PUT/POST 必须被准确识别");

                // P1 回归：即使上传前聊天区已有一条 HR 消息（非空基线），若无客观上传证据，延迟历史图片同样绝不能误判为 SENT
                org.json.JSONObject hrMsgBaseline = new org.json.JSONObject()
                        .put("rootFound", true)
                        .put("imageCount", 0)
                        .put("totalOwnCount", 0)
                        .put("totalMessageCount", 1);
                Boolean nonEmptyWithoutUpload = ReflectionTestUtils.invokeMethod(Boss.class, "isCandidateNewTailImage",
                        hrMsgBaseline, Set.of(), slowAfter, false, false);
                assertEquals(Boolean.FALSE, nonEmptyWithoutUpload,
                        "已有 HR 消息但无客观上传证据时，延迟历史图片仍不得误判为本次发送成功");

                // 对照：若确实观察到真实图片上传成功响应，则正常确认
                Boolean slowIsNewWithUpload = ReflectionTestUtils.invokeMethod(Boss.class, "isCandidateNewTailImage",
                        emptyBaseline, emptyKeys, slowAfter, false, true);
                assertEquals(Boolean.TRUE, slowIsNewWithUpload,
                        "真实发生图片上传成功响应并出现尾部图片时应能正常确认");

                // P1 回归（本地 blob: 预览绝不能单独证明发送成功）：
                org.json.JSONObject localPreviewOnly = new org.json.JSONObject()
                        .put("rootFound", true)
                        .put("imageCount", 1)
                        .put("totalOwnCount", 1)
                        .put("totalMessageCount", 1)
                        .put("sending", false)
                        .put("failed", false)
                        .put("lastOwnIsImage", true)
                        .put("lastImageKey", "h:localblob1:32")
                        .put("lastImageHistorical", false)
                        .put("lastImageLocalPreview", true);
                assertEquals(Boolean.FALSE,
                        ReflectionTestUtils.invokeMethod(Boss.class, "isCandidateNewTailImage",
                                emptyBaseline, emptyKeys, localPreviewOnly, false, false),
                        "仅有本地 blob: 预览且无上传成功响应时，绝不能判定为发送成功");
                assertEquals(Boolean.FALSE,
                        ReflectionTestUtils.invokeMethod(Boss.class, "isCandidateNewTailImage",
                                emptyBaseline, emptyKeys, localPreviewOnly, true, false),
                        "本地 blob: 预览即使曾闪烁过发送态，未收到真实上传成功响应前仍不得判定为发送成功");
                assertEquals(Boolean.TRUE,
                        ReflectionTestUtils.invokeMethod(Boss.class, "isCandidateNewTailImage",
                                emptyBaseline, emptyKeys, localPreviewOnly, false, true),
                        "本地预览气泡已伴随真实上传 2xx/3xx 成功响应时应允许正常确认");
                org.json.JSONObject localPreviewFailed = new org.json.JSONObject(localPreviewOnly.toString())
                        .put("failed", true)
                        .put("status", "发送失败");
                assertEquals(Boolean.TRUE,
                        ReflectionTestUtils.invokeMethod(Boss.class, "isCandidateNewTailImage",
                                emptyBaseline, emptyKeys, localPreviewFailed, false, false),
                        "本地预览气泡标红发送失败时必须立刻放行以识别为 FAILED");
            } finally {
                slowHistChat.close();
            }

            // 7. 真 Chromium 端到端回归：0 秒生成本地 blob: 预览（0 次上传请求），4.2 秒后标红「发送失败」 -> 必须等出 FAILED，绝不能在 2~3 秒提前误判 SENT
            Page localPreviewFailPage = context.newPage();
            try {
                localPreviewFailPage.navigate("https://www.zhipin.com/web/geek/chat-local-preview-fail-4200");
                localPreviewFailPage.waitForSelector("#imgInput", new Page.WaitForSelectorOptions()
                        .setState(com.microsoft.playwright.options.WaitForSelectorState.ATTACHED));
                Boss.ImageResumeOutcome previewFailOutcome = ReflectionTestUtils.invokeMethod(
                        boss, "sendImageResume", localPreviewFailPage, null, null, null);
                assertEquals(Boss.ImageResumeOutcome.FAILED, previewFailOutcome,
                        "0s 本地 blob: 预览 + 4.2s 标红失败（0 上传请求）必须判定为 FAILED，绝不能提前误判 SENT");
            } finally {
                localPreviewFailPage.close();
            }

            // 8. 真 Chromium 端到端回归：0 秒生成本地 blob: 预览，1.3 秒替换为远端 https:// 图片并显示「送达」（且在 Beta 详细诊断下写入脱敏事件）
            java.util.Properties betaProps = new java.util.Properties();
            betaProps.setProperty("version", "1.2.4-beta.2");
            var diagSvc = new com.zeqi.application.diagnostics.BrowserDiagnosticsService(
                    new com.zeqi.application.diagnostics.DiagnosticLogSanitizer(),
                    Optional.of(new org.springframework.boot.info.BuildProperties(betaProps)));
            boss.setDiagnosticsService(diagSvc);
            Page blobToRemotePage = context.newPage();
            try {
                blobToRemotePage.navigate("https://www.zhipin.com/web/geek/chat-blob-to-remote");
                blobToRemotePage.waitForSelector("#imgInput", new Page.WaitForSelectorOptions()
                        .setState(com.microsoft.playwright.options.WaitForSelectorState.ATTACHED));
                Boss.ImageResumeOutcome transitionOutcome = ReflectionTestUtils.invokeMethod(
                        boss, "sendImageResume", blobToRemotePage, null, null, null);
                assertEquals(Boss.ImageResumeOutcome.SENT, transitionOutcome,
                        "同一新气泡由本地 blob: 预览替换为远端图片地址时必须判定为 SENT，不能卡死在图简待核对");
                var events = diagSvc.getRecentEvents(10);
                assertTrue(events.stream().anyMatch(ev -> "BOSS_IMAGE_RECEIPT".equals(ev.code())
                        && "SENT".equals(ev.meta().get("outcome"))
                        && Boolean.TRUE.equals(ev.meta().get("observedPreviewToRemote"))),
                        "详细诊断模式下应记录脱敏的 BOSS_IMAGE_RECEIPT 事件");
            } finally {
                blobToRemotePage.close();
            }

            // 9. 真 Chromium 端到端回归：陌生路径 >=1KB 物理上传成功 + 存在隐藏「发送失败/上传中」节点 + 可见「送达」 -> 忽略隐藏失败节点并真实稳定满 3 秒确认 SENT
            Page customPayloadHiddenFailPage = context.newPage();
            try {
                customPayloadHiddenFailPage.navigate("https://www.zhipin.com/web/geek/chat-custom-payload-hidden-fail");
                customPayloadHiddenFailPage.waitForSelector("#imgInput", new Page.WaitForSelectorOptions()
                        .setState(com.microsoft.playwright.options.WaitForSelectorState.ATTACHED));
                long directStartNs = System.nanoTime();
                Boss.ImageResumeOutcome directOutcome = ReflectionTestUtils.invokeMethod(
                        boss, "sendImageResume", customPayloadHiddenFailPage, null, null, null);
                long directElapsedMs = (System.nanoTime() - directStartNs) / 1_000_000L;
                assertEquals(Boss.ImageResumeOutcome.SENT, directOutcome,
                        "真实物理上传成功且气泡同时存在隐藏「发送失败」节点与可见「送达」时，必须忽略隐藏失败并稳定识别为 SENT");
                assertTrue(directElapsedMs >= 2900L,
                        "确认 SENT 前必须经历真实连续稳定 3 秒窗口，实际耗时仅 " + directElapsedMs + "ms");
            } finally {
                customPayloadHiddenFailPage.close();
            }

            // 10. 真 Chromium 端到端回归：隐藏「送达」与隐藏「发送失败/上传中」节点均必须被过滤
            Page hiddenStatusPage = context.newPage();
            try {
                hiddenStatusPage.navigate("https://www.zhipin.com/web/geek/chat-hidden-delivered-status");
                hiddenStatusPage.waitForSelector(".chat-message .im-list");
                org.json.JSONObject hiddenState = ReflectionTestUtils.invokeMethod(boss, "readOwnImageMessageState", hiddenStatusPage);
                assertNotNull(hiddenState);
                assertEquals("已读", hiddenState.optString("status", ""),
                        "隐藏的「送达」节点必须被过滤，只能读取当前可见的状态文案「已读」");
                org.json.JSONObject oneOwnBaseline = new org.json.JSONObject()
                        .put("rootFound", true).put("imageCount", 0).put("totalOwnCount", 1).put("totalMessageCount", 1);
                Boolean hiddenCandidate = ReflectionTestUtils.invokeMethod(
                        Boss.class, "isCandidateNewTailImage", oneOwnBaseline, Set.of(), hiddenState, false, false, false);
                assertEquals(Boolean.FALSE, hiddenCandidate,
                        "可见状态为「已读」且无上传/预览证据时，绝不能因隐藏的「送达」节点误判为成功");

                // 嵌套场景：同一 .message-status 容器内含隐藏「送达」与可见「已读」
                hiddenStatusPage.evaluate("""
                    () => {
                      const li = document.querySelector('li[data-mid="hist-hidden-1"]');
                      li.innerHTML = '<div class="message-content"><img src="https://img.bosszhipin.com/old-resume.png" /></div>'
                        + '<div class="message-status"><span style="display:none">送达</span><span>已读</span></div>';
                    }
                    """);
                org.json.JSONObject nestedState = ReflectionTestUtils.invokeMethod(boss, "readOwnImageMessageState", hiddenStatusPage);
                assertEquals("已读", nestedState.optString("status", ""),
                        "嵌套在 .message-status 中的隐藏「送达」也必须被过滤，只取可见的「已读」");

                // 隐藏失败/上传中场景：<span hidden>发送失败</span> + <span class="read-tag">送达</span> -> 绝不能误判为 failed=true 或 sending=true
                hiddenStatusPage.evaluate("""
                    () => {
                      const li = document.querySelector('li[data-mid="hist-hidden-1"]');
                      li.innerHTML = '<div class="message-content"><img src="https://img.bosszhipin.com/old-resume.png" /></div>'
                        + '<span hidden>发送失败</span>'
                        + '<span style="display:none" class="message-fail">上传失败</span>'
                        + '<span style="visibility:hidden" class="uploading">上传中</span>'
                        + '<span class="read-tag">送达</span>';
                    }
                    """);
                org.json.JSONObject hiddenFailState = ReflectionTestUtils.invokeMethod(boss, "readOwnImageMessageState", hiddenStatusPage);
                assertEquals("送达", hiddenFailState.optString("status", ""),
                        "隐藏失败节点存在时，可见状态仍应读取为「送达」");
                assertFalse(hiddenFailState.optBoolean("failed", true),
                        "隐藏的「发送失败」/ message-fail 节点绝不能导致 failed=true");
                assertFalse(hiddenFailState.optBoolean("sending", true),
                        "隐藏的「上传中」/ uploading 节点绝不能导致 sending=true");

                // .message-content 内部状态标签 + 协议相对地址 //img.bosszhipin.com/... 兼容验证
                hiddenStatusPage.evaluate("""
                    () => {
                      const li = document.querySelector('li[data-mid="hist-hidden-1"]');
                      li.innerHTML = '<div class="message-content"><i class="status-delivery">送达</i><img src="//img.bosszhipin.com/proto-rel.png" /></div>';
                    }
                    """);
                org.json.JSONObject insideContentState = ReflectionTestUtils.invokeMethod(boss, "readOwnImageMessageState", hiddenStatusPage);
                assertEquals("送达", insideContentState.optString("status", ""),
                        "图片气泡 .message-content 内部的可见「送达」状态节点必须被正常识别");
                assertTrue(insideContentState.optBoolean("lastImageRemoteUrl", false),
                        "协议相对远端地址 //img.bosszhipin.com/... 必须识别为有效远端图片");

                // CSS 伪元素 ::after { content: "送达" } 状态识别，且隐藏伪元素仍被过滤
                hiddenStatusPage.evaluate("""
                    () => {
                      const st = document.createElement('style');
                      st.textContent = '.pseudo-del::after { content: "送达"; display: inline-block; }';
                      document.head.appendChild(st);
                      const li = document.querySelector('li[data-mid="hist-hidden-1"]');
                      li.innerHTML = '<div class="message-content"><img src="https://img.bosszhipin.com/old-resume.png" /></div>'
                        + '<span class="pseudo-del" style="display:none"></span>'
                        + '<span class="read-status">已读</span>';
                    }
                    """);
                org.json.JSONObject hiddenPseudoState = ReflectionTestUtils.invokeMethod(boss, "readOwnImageMessageState", hiddenStatusPage);
                assertEquals("已读", hiddenPseudoState.optString("status", ""),
                        "隐藏的伪元素送达节点必须被过滤");

                hiddenStatusPage.evaluate("""
                    () => {
                      const li = document.querySelector('li[data-mid="hist-hidden-1"]');
                      li.innerHTML = '<div class="message-content"><img src="https://img.bosszhipin.com/old-resume.png" /></div>'
                        + '<span class="pseudo-del"></span>';
                    }
                    """);
                org.json.JSONObject visiblePseudoState = ReflectionTestUtils.invokeMethod(boss, "readOwnImageMessageState", hiddenStatusPage);
                assertEquals("送达", visiblePseudoState.optString("status", ""),
                        "可见的 CSS ::after 伪元素「送达」状态必须被正常识别");
            } finally {
                hiddenStatusPage.close();
            }

            // 11. 真 Chromium 端到端回归：真实上传后 0.1s 先显示「送达」，2.6s 转为「发送失败」 -> 必须拦截并返回 FAILED，绝不能在 ~2s 提前误判 SENT
            Page failAt2600Page = context.newPage();
            try {
                failAt2600Page.navigate("https://www.zhipin.com/web/geek/chat-delivered-then-fail-2600");
                failAt2600Page.waitForSelector("#imgInput", new Page.WaitForSelectorOptions()
                        .setState(com.microsoft.playwright.options.WaitForSelectorState.ATTACHED));
                Boss.ImageResumeOutcome fail2600Outcome = ReflectionTestUtils.invokeMethod(
                        boss, "sendImageResume", failAt2600Page, null, null, null);
                assertEquals(Boss.ImageResumeOutcome.FAILED, fail2600Outcome,
                        "先闪送达、2.6 秒后变「发送失败」时，真实 3 秒稳定窗口必须捕获失败并返回 FAILED");
            } finally {
                failAt2600Page.close();
            }

            // 12. 真 Chromium 端到端回归（复检员 P1 精确反例）：页面已有本人文字，选图后无真实图片上传，
            // 仅发出 5KB+ 普通 JSON 设置保存 POST + 2KB 普通二进制业务 POST，1.5s 后异步加载一张带可见「送达」的历史图 -> 必须返回 UNCONFIRMED，绝不误判 SENT
            Page histDeliveredNoUploadPage = context.newPage();
            try {
                histDeliveredNoUploadPage.navigate("https://www.zhipin.com/web/geek/chat-hist-delivered-no-upload-1500");
                histDeliveredNoUploadPage.waitForSelector("#imgInput", new Page.WaitForSelectorOptions()
                        .setState(com.microsoft.playwright.options.WaitForSelectorState.ATTACHED));
                Boss.ImageResumeOutcome histNoUploadOutcome = ReflectionTestUtils.invokeMethod(
                        boss, "sendImageResume", histDeliveredNoUploadPage, null, null, null);
                assertEquals(Boss.ImageResumeOutcome.UNCONFIRMED, histNoUploadOutcome,
                        "5KB 普通 JSON / 2KB 非图片二进制请求叠加 1.5s 异步历史图时，必须返回 UNCONFIRMED 绝不能误判 SENT");
            } finally {
                histDeliveredNoUploadPage.close();
            }
        } finally {
            context.close();
        }
    }

    /**
     * 真实 Chromium + 本机回环 HTTP（严禁挂 context.route 拦截）：
     * 精确复现真实网络下 Playwright onRequest -> rawRequestHeaders 与 onResponse 的事件时序，
     * 验证去掉 onRequest 阻塞 allHeaders() 后，POST /wapi/zpupload/quicklyUpload 能在 ~4s 确认 SENT 且 inFlightAtEnd=0，
     * 同时验证「其他 /web/geek/chat 标签页计数」「秒读已读」及「可见失败图标快速识别 FAILED」。
     */
    @Test
    void bossRealNetworkLoopbackWithoutRouteInterceptionClearsInFlightAndDetectsReceipt(@TempDir Path tempDir) throws Exception {
        byte[] tinyPng = Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=");
        Path pngFile = tempDir.resolve("resume-loopback.png");
        Files.write(pngFile, tinyPng);

        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String baseUrl = "http://127.0.0.1:" + port;
        server.createContext("/img/resume.png", ex -> {
            ex.getResponseHeaders().add("Content-Type", "image/png");
            ex.sendResponseHeaders(200, tinyPng.length);
            try (var os = ex.getResponseBody()) { os.write(tinyPng); }
        });
        server.createContext("/wapi/zpupload/quicklyUpload", ex -> {
            ex.getRequestBody().readAllBytes();
            byte[] body = ("{\"code\":0,\"zpData\":{\"url\":\"" + baseUrl + "/img/resume.png\"}}")
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            ex.sendResponseHeaders(200, body.length);
            try (var os = ex.getResponseBody()) { os.write(body); }
        });
        java.util.function.Function<String, String> chatHtml = (mode) -> """
                <html><body>
                  <div class="chat-conversation"><div class="top-info">测试企业 运营专员</div></div>
                  <div class="chat-message"><ul class="im-list">
                    <li class="message-item item-myself" data-mid="greet-1">
                      <div class="message-content"><p class="text">您好，简历方便看看吗？</p></div>
                      <span class="status-delivery">送达</span>
                    </li>
                  </ul></div>
                  <div class="btn-sendimg" aria-label="发送图片">
                    <input id="imgInput" type="file" style="display:none" accept="image/png,image/jpeg" />
                  </div>
                  <script>
                    document.getElementById('imgInput').addEventListener('change', (e) => {
                      if (!e.target.files || !e.target.files.length) return;
                      fetch('/wapi/zpupload/quicklyUpload', {
                        method: 'POST',
                        headers: { 'Content-Type': 'application/x-www-form-urlencoded;charset=UTF-8' },
                        body: 'md5=deadbeef&fileName=resume.png'
                      }).then(r => r.json()).then(d => {
                        const li = document.createElement('li');
                        li.className = 'message-item item-myself';
                        li.setAttribute('data-mid', 'img-live-1');
                        const mode = '%s';
                        if (mode === 'delivered') {
                          li.innerHTML = '<div class="message-content"><i class="status-delivery">送达</i><img src="' + d.zpData.url + '" /></div>';
                        } else if (mode === 'read') {
                          li.innerHTML = '<div class="message-content"><i class="status-read">已读</i><img src="' + d.zpData.url + '" /></div>';
                        } else if (mode === 'icon-fail') {
                          li.innerHTML = '<div class="message-content"><img src="' + d.zpData.url + '" /></div><i class="icon-fail">!</i>';
                        }
                        document.querySelector('.chat-message .im-list').appendChild(li);
                      });
                    });
                  </script>
                </body></html>
                """.formatted(mode);
        server.createContext("/web/geek/chat", ex -> {
            String query = Objects.toString(ex.getRequestURI().getQuery(), "");
            String mode = query.contains("mode=read") ? "read"
                    : (query.contains("mode=icon-fail") ? "icon-fail" : "delivered");
            byte[] body = chatHtml.apply(mode).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "text/html; charset=utf-8");
            ex.sendResponseHeaders(200, body.length);
            try (var os = ex.getResponseBody()) { os.write(body); }
        });
        server.start();

        BrowserContext context = launchRealPersistentContext(tempDir.resolve("profile-loopback-noroute"), true);
        try {
            // 故意保持一个用户常驻的 /web/geek/chat 页签，验证 otherBossChatTabsOpen 探针准确计数
            Page existingChatTab = context.pages().isEmpty() ? context.newPage() : context.pages().getFirst();
            existingChatTab.navigate(baseUrl + "/web/geek/chat?mode=delivered");
            existingChatTab.waitForSelector("#imgInput", new Page.WaitForSelectorOptions()
                    .setState(com.microsoft.playwright.options.WaitForSelectorState.ATTACHED));

            BossService bossService = mock(BossService.class);
            BossResumeImageService imgService = mock(BossResumeImageService.class);
            when(imgService.getCurrentImagePath()).thenReturn(Optional.of(pngFile));
            Boss boss = new Boss(bossService, null, imgService);

            java.util.Properties betaProps = new java.util.Properties();
            betaProps.setProperty("version", "1.2.6-beta.1");
            var diagSvc = new com.zeqi.application.diagnostics.BrowserDiagnosticsService(
                    new com.zeqi.application.diagnostics.DiagnosticLogSanitizer(),
                    Optional.of(new org.springframework.boot.info.BuildProperties(betaProps)));
            boss.setDiagnosticsService(diagSvc);

            // 1. 无 context.route 真实回环 POST /wapi/zpupload/quicklyUpload + 送达 -> 必须 ~4s 内判 SENT 且 inFlightAtEnd=0
            Page liveDelivered = context.newPage();
            try {
                liveDelivered.navigate(baseUrl + "/web/geek/chat?mode=delivered");
                liveDelivered.waitForSelector("#imgInput", new Page.WaitForSelectorOptions()
                        .setState(com.microsoft.playwright.options.WaitForSelectorState.ATTACHED));
                long startNs = System.nanoTime();
                Boss.ImageResumeOutcome res = ReflectionTestUtils.invokeMethod(
                        boss, "sendImageResume", liveDelivered, null, null, null);
                long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
                assertEquals(Boss.ImageResumeOutcome.SENT, res,
                        "真实网络回环（无 context.route）下，quicklyUpload 200 + 送达必须正常返回 SENT，不能卡满 45 秒");
                assertTrue(elapsedMs >= 2_900L && elapsedMs < 15_000L,
                        "应满足 3 秒稳定窗口且绝不能卡满 45 秒超时，实际耗时 " + elapsedMs + "ms");
                var ev = diagSvc.getRecentEvents(1).getFirst();
                assertEquals("BOSS_IMAGE_RECEIPT", ev.code());
                assertEquals("SENT", ev.meta().get("outcome"));
                assertEquals(0, ((Number) ev.meta().get("inFlightAtEnd")).intValue(),
                        "真实网络下 inFlightAtEnd 必须归零（严防 onRequest allHeaders 重入泄漏）");
                assertEquals(1, ((Number) ev.meta().get("otherBossChatTabsOpen")).intValue(),
                        "详细探针应准确识别同浏览器中另开 1 个 /web/geek/chat 标签页");
                assertEquals("delivered", ev.meta().get("statusBucket"));
                assertTrue(String.valueOf(ev.meta().get("uploadSamples")).contains("quicklyUpload"));
            } finally {
                liveDelivered.close();
            }

            // 2. 真实回环 + HR 秒读「已读」 -> 必须正常返回 SENT 且 inFlightAtEnd=0
            Page liveRead = context.newPage();
            try {
                liveRead.navigate(baseUrl + "/web/geek/chat?mode=read");
                liveRead.waitForSelector("#imgInput", new Page.WaitForSelectorOptions()
                        .setState(com.microsoft.playwright.options.WaitForSelectorState.ATTACHED));
                Boss.ImageResumeOutcome res = ReflectionTestUtils.invokeMethod(
                        boss, "sendImageResume", liveRead, null, null, null);
                assertEquals(Boss.ImageResumeOutcome.SENT, res);
                var ev = diagSvc.getRecentEvents(1).getFirst();
                assertEquals(0, ((Number) ev.meta().get("inFlightAtEnd")).intValue());
                assertEquals("read", ev.meta().get("statusBucket"));
            } finally {
                liveRead.close();
            }

            // 3. 真实回环 + 可见失败图标 icon-fail -> 必须立即识别为 FAILED 并记录脱敏 bubbleClasses
            Page liveFail = context.newPage();
            try {
                liveFail.navigate(baseUrl + "/web/geek/chat?mode=icon-fail");
                liveFail.waitForSelector("#imgInput", new Page.WaitForSelectorOptions()
                        .setState(com.microsoft.playwright.options.WaitForSelectorState.ATTACHED));
                Boss.ImageResumeOutcome res = ReflectionTestUtils.invokeMethod(
                        boss, "sendImageResume", liveFail, null, null, null);
                assertEquals(Boss.ImageResumeOutcome.FAILED, res,
                        "可见 icon-fail 失败图标必须快速识别为 FAILED，不能白等 45 秒");
                var ev = diagSvc.getRecentEvents(1).getFirst();
                assertEquals("FAILED", ev.meta().get("outcome"));
                assertEquals("failed", ev.meta().get("statusBucket"));
                assertTrue(String.valueOf(ev.meta().get("lastBubbleClasses")).contains("icon-fail"));
            } finally {
                liveFail.close();
            }
        } finally {
            context.close();
            server.stop(0);
        }
    }

    @Test
    void bossWaitForChatConnectionReadyPumpsRealChromiumWebSocketFramesWithoutHang(@TempDir Path tempDir) throws Exception {
        // 1. 纯 JDK RFC-6455 最小回环 WebSocket 服务端：
        //    - /chatws?mode=delayed-250：握手后延迟 250ms 推送 1 个服务端文本帧
        //    - /telemetry：握手后立刻狂推 3 帧（用于验证非聊天 WS 不误放行半开 /chatws）
        //    - /chatws?mode=silent：握手后永不推帧（模拟半开死连）
        java.net.ServerSocket wsServer = new java.net.ServerSocket(0, 16, java.net.InetAddress.getByName("127.0.0.1"));
        int wsPort = wsServer.getLocalPort();
        java.util.concurrent.ExecutorService wsPool = java.util.concurrent.Executors.newCachedThreadPool();
        java.util.concurrent.atomic.AtomicBoolean running = new java.util.concurrent.atomic.AtomicBoolean(true);
        wsPool.submit(() -> {
            while (running.get()) {
                try {
                    java.net.Socket client = wsServer.accept();
                    wsPool.submit(() -> handleMinimalTestWebSocket(client));
                } catch (Exception ignored) {
                    break;
                }
            }
        });

        com.sun.net.httpserver.HttpServer httpServer = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        int httpPort = httpServer.getAddress().getPort();
        httpServer.createContext("/web/geek/chat", ex -> {
            String query = ex.getRequestURI().getQuery() != null ? ex.getRequestURI().getQuery() : "";
            String html = query.contains("mode=silent")
                    ? """
                      <html><body><script>
                        window.__tel = new WebSocket('ws://127.0.0.1:%d/telemetry');
                        window.__chat = new WebSocket('ws://127.0.0.1:%d/chatws?mode=silent');
                      </script></body></html>
                      """.formatted(wsPort, wsPort)
                    : """
                      <html><body><script>
                        window.__chat = new WebSocket('ws://127.0.0.1:%d/chatws?mode=delayed-250');
                      </script></body></html>
                      """.formatted(wsPort);
            byte[] bytes = html.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "text/html; charset=utf-8");
            ex.sendResponseHeaders(200, bytes.length);
            try (var os = ex.getResponseBody()) { os.write(bytes); }
        });
        httpServer.start();

        BrowserContext context = launchRealPersistentContext(tempDir.resolve("profile-ws-event-wait"), true);
        try {
            Boss boss = new Boss(mock(BossService.class), null, null);
            Class<?> trackerCls = Class.forName("com.zeqi.worker.boss.Boss$BossChatWsTracker");
            var ctor = trackerCls.getDeclaredConstructor(boolean.class);
            ctor.setAccessible(true);

            // A. 250ms 后产生真实 WebSocket 首帧 -> 事件驱动等待必须在 < 3000ms 内完成（绝非 Thread.sleep 死等 12s）
            Page pageOk = context.newPage();
            AutoCloseable trackerOk = (AutoCloseable) ctor.newInstance(true);
            try {
                ReflectionTestUtils.invokeMethod(trackerOk, "attachPage", pageOk);
                pageOk.navigate("http://127.0.0.1:" + httpPort + "/web/geek/chat?mode=delayed-250");
                // 等待 WS 对象建立（< 1s）
                long waitStart = System.nanoTime();
                while (System.nanoTime() - waitStart < 3_000_000_000L
                        && !Boolean.TRUE.equals(ReflectionTestUtils.invokeMethod(trackerOk, "isWaitingForInitialHandshake", pageOk))) {
                    pageOk.waitForTimeout(20);
                    if (Boolean.FALSE.equals(ReflectionTestUtils.invokeMethod(trackerOk, "isHalfOpenDeadWs", pageOk))
                            && ((Number) ((java.util.Map<?, ?>) ReflectionTestUtils.invokeMethod(trackerOk, "snapshotDetailed", pageOk))
                            .get("wsFramesRecvBefore")).intValue() > 0) {
                        break;
                    }
                }
                long t0 = System.nanoTime();
                ReflectionTestUtils.invokeMethod(boss, "waitForChatConnectionReady", pageOk, trackerOk);
                long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
                assertTrue(elapsedMs < 3_000L,
                        "250ms 后到达的真实 WS 首帧必须由事件驱动等待快速解除，绝不可死等 12s，实际耗时=" + elapsedMs + "ms");
                assertEquals(Boolean.FALSE, ReflectionTestUtils.invokeMethod(trackerOk, "isHalfOpenDeadWs", pageOk),
                        "真实聊天 WS 收到首帧后必须判为健康连接");
            } finally {
                trackerOk.close();
                pageOk.close();
            }

            // B. 非聊天 /telemetry 狂推帧但 /chatws 静默半开 -> 仍必须识别为半开死连
            Page pageSilent = context.newPage();
            AutoCloseable trackerSilent = (AutoCloseable) ctor.newInstance(true);
            try {
                ReflectionTestUtils.invokeMethod(trackerSilent, "attachPage", pageSilent);
                pageSilent.navigate("http://127.0.0.1:" + httpPort + "/web/geek/chat?mode=silent");
                pageSilent.waitForTimeout(400);
                assertEquals(Boolean.TRUE, ReflectionTestUtils.invokeMethod(trackerSilent, "isHalfOpenDeadWs", pageSilent),
                        "非聊天 /telemetry 收到帧不得误放行 0 收帧的 /chatws 半开连接");
            } finally {
                trackerSilent.close();
                pageSilent.close();
            }
        } finally {
            running.set(false);
            try { context.close(); } catch (Exception ignored) {}
            try { httpServer.stop(0); } catch (Exception ignored) {}
            try { wsServer.close(); } catch (Exception ignored) {}
            wsPool.shutdownNow();
        }
    }

    /**
     * [PIT-14] 真实 Chromium 回归：
     * 1) Boss 详情页真实轻聊弹窗 startchat-dialog（.startchat-content .message > ul.message-list，li.message-item 无 .item-myself，
     *    span.status.sending「发送中」→ span.status.success「已发送」/ span.status.error「失败」）；
     * 2) 完整聊天页 /web/geek/chat 的 CSS ::after 伪元素「送达」、气泡内 .status-read「已读」、多行 <br> 招呼语、
     *    clearRouteQuery() 清参 URL 兼容、隐藏状态防伪造与跨页跳转拦截。
     */
    @Test
    void bossStartchatDialogAndFullChatTextReceiptCoverage(@TempDir Path tempDir) throws Exception {
        BrowserContext context = launchRealPersistentContext(tempDir.resolve("profile-text-receipt"), true);
        try {
            context.route("https://www.zhipin.com/**", route -> {
                String url = route.request().url();
                if (url.contains("/job_detail/startchat-real.html")) {
                    route.fulfill(new Route.FulfillOptions()
                            .setContentType("text/html; charset=utf-8")
                            .setBody("""
                                    <html><head><style>
                                      .startchat-dialog .startchat-content { display:flex; width:700px; height:450px; }
                                      .startchat-dialog .startchat-content .message { height:328px; }
                                      .startchat-dialog .startchat-content .message-list { height:100%; }
                                    </style></head><body>
                                      <div class="dialog-wrap startchat-dialog">
                                        <div class="dialog-container">
                                          <div class="dialog-title"><i class="icon-close"></i></div>
                                          <div class="startchat-content">
                                            <div class="left">
                                              <div class="message"><ul class="message-list"></ul></div>
                                              <div class="edit-area">
                                                <textarea class="input-area" placeholder="请简短描述您的问题"></textarea>
                                                <div class="send-message disable">发送</div>
                                              </div>
                                            </div>
                                            <div class="right"><div class="title">订阅回复消息</div></div>
                                          </div>
                                        </div>
                                      </div>
                                    </body></html>
                                    """));
                } else if (url.contains("/web/geek/chat-sidebar-only")) {
                    route.fulfill(new Route.FulfillOptions()
                            .setContentType("text/html; charset=utf-8")
                            .setBody("""
                                    <html><body>
                                      <div class="friend-list">
                                        <div class="friend-content selected">
                                          <span class="name-text">王女士</span>
                                          <span class="company-name">某科技</span>
                                          <span class="time">14:20</span>
                                          <span class="last-msg-text">旧消息预览</span>
                                        </div>
                                      </div>
                                      <div class="chat-message"><ul class="im-list"></ul></div>
                                    </body></html>
                                    """));
                } else if (url.contains("/web/geek/chat-existing-old")) {
                    route.fulfill(new Route.FulfillOptions()
                            .setContentType("text/html; charset=utf-8")
                            .setBody("""
                                    <html><body>
                                      <div class="chat-conversation"><div class="base-info"><span class="name-text">李先生</span><span class="company-name">旧企</span></div></div>
                                      <div class="chat-message"><ul class="im-list">
                                        <li class="message-item item-myself">
                                          <div class="message-content"><p class="text">您好，我对贵司这个岗位非常感兴趣，期待进一步沟通！</p></div>
                                          <span class="status-read">已读</span>
                                        </li>
                                      </ul></div>
                                      <div id="chat-input" class="chat-input" contenteditable="true"></div>
                                      <button type="send" class="btn-send">发送</button>
                                      <script>
                                        document.querySelector('.btn-send').addEventListener('click', () => {
                                          fetch('https://www.zhipin.com/__test_send_click?page=full-existing-old').catch(() => {});
                                          const text = document.getElementById('chat-input').innerText.trim();
                                          const li = document.createElement('li');
                                          li.className = 'message-item item-myself';
                                          li.innerHTML = '<div class="message-content"><p class="text"></p></div><span class="status-delivery">送达</span>';
                                          li.querySelector('p.text').textContent = text;
                                          document.querySelector('.chat-message .im-list').appendChild(li);
                                        });
                                      </script>
                                    </body></html>
                                    """));
                } else if (url.contains("/job_detail/full-existing-old.html")) {
                    route.fulfill(new Route.FulfillOptions()
                            .setContentType("text/html; charset=utf-8")
                            .setBody("""
                                    <html><body>
                                      <div class="job-op"><a id="chatBtn" class="btn-startchat" href="https://www.zhipin.com/web/geek/chat-existing-old">立即沟通</a></div>
                                    </body></html>
                                    """));
                } else if (url.contains("/web/geek/chat")) {
                    route.fulfill(new Route.FulfillOptions()
                            .setContentType("text/html; charset=utf-8")
                            .setBody("""
                                    <html><head><style>
                                      .pseudo-del::after { content: "送达"; display: inline-block; }
                                    </style></head><body>
                                      <div class="friend-list">
                                        <div class="friend-content selected">
                                          <span class="name-text">招聘者A</span>
                                          <span class="time">14:20</span>
                                          <span class="last-msg-text">上一条预览</span>
                                        </div>
                                      </div>
                                      <div class="chat-conversation"><div class="base-info"><span class="name-text">招聘者A</span><span class="company-name">公司A</span><span class="active-time">刚刚活跃</span></div></div>
                                      <div class="chat-message"><ul class="im-list"></ul></div>
                                    </body></html>
                                    """));
                } else if (url.contains("/job_detail/autogreet-sending.html") || url.contains("/job_detail/autogreet-onfocus.html") || url.contains("/job_detail/autogreet-slow-timeout.html")) {
                    boolean onFocusMode = url.contains("autogreet-onfocus");
                    boolean slowTimeoutMode = url.contains("autogreet-slow-timeout");
                    route.fulfill(new Route.FulfillOptions()
                            .setContentType("text/html; charset=utf-8")
                            .setBody("""
                                    <html><head><style>
                                      .startchat-dialog .startchat-content { display:flex; width:700px; height:450px; }
                                      .startchat-dialog .startchat-content .message { height:328px; }
                                      .startchat-dialog .startchat-content .message-list { height:100%; }
                                    </style></head><body>
                                      <div class="job-op"><a id="chatBtn" class="btn-startchat" href="javascript:;">立即沟通</a></div>
                                      <div id="mount"></div>
                                      <script>
                                        const greeting = '您好，我对贵司这个岗位非常感兴趣，期待进一步沟通！';
                                        const onFocusMode = __ON_FOCUS__;
                                        const slowTimeoutMode = __SLOW_TIMEOUT__;
                                        document.getElementById('chatBtn').addEventListener('click', () => {
                                          document.getElementById('chatBtn').textContent = '继续沟通';
                                          document.getElementById('mount').innerHTML = `
                                            <div class="dialog-wrap startchat-dialog">
                                              <div class="dialog-container">
                                                <div class="dialog-title"><div class="startchat-title">陈女士 · 某企</div><i class="icon-close"></i></div>
                                                <div class="startchat-content">
                                                  <div class="left">
                                                    <div class="message"><ul class="message-list"></ul></div>
                                                    <div class="edit-area">
                                                      <textarea class="input-area" placeholder="请简短描述您的问题"></textarea>
                                                      <div class="send-message disable">发送</div>
                                                    </div>
                                                  </div>
                                                  <div class="right"><div class="title">订阅回复消息</div></div>
                                                </div>
                                              </div>
                                            </div>`;
                                          const list = document.querySelector('.startchat-content .message > .message-list');
                                          const ta = document.querySelector('.input-area');
                                          const btn = document.querySelector('.send-message');
                                          const appendAuto = (delaySuccessMs) => {
                                            if (list.children.length > 0) return;
                                            const li = document.createElement('li');
                                            li.className = 'message-item';
                                            li.innerHTML = '<span class="status sending">发送中</span><p class="text"></p>';
                                            li.querySelector('p.text').textContent = greeting;
                                            list.appendChild(li);
                                            if (delaySuccessMs > 0) {
                                              setTimeout(() => {
                                                const st = li.querySelector('.status');
                                                st.classList.remove('sending');
                                                st.classList.add('success');
                                                st.textContent = '已发送';
                                              }, delaySuccessMs);
                                            }
                                          };
                                          if (slowTimeoutMode) {
                                            appendAuto(0); // 保持 sending 超过 3s 等待窗，模拟慢网/超时
                                          } else if (!onFocusMode) {
                                            appendAuto(450);
                                          } else {
                                            ta.addEventListener('focus', () => appendAuto(100), { once: true });
                                          }
                                          ta.addEventListener('input', () => {
                                            if (ta.value.trim()) btn.classList.remove('disable');
                                            else btn.classList.add('disable');
                                          });
                                          btn.addEventListener('click', () => {
                                            fetch('https://www.zhipin.com/__test_send_click?page=' + encodeURIComponent(location.pathname)).catch(() => {});
                                          });
                                        });
                                      </script>
                                    </body></html>
                                    """.replace("__ON_FOCUS__", String.valueOf(onFocusMode))
                                    .replace("__SLOW_TIMEOUT__", String.valueOf(slowTimeoutMode))));
                } else if (url.contains("/job_detail/autogreet-same.html") || url.contains("/job_detail/autogreet-diff.html")) {
                    String autoText = url.contains("autogreet-same")
                            ? "您好，我对贵司这个岗位非常感兴趣，期待进一步沟通！"
                            : "您好，方便聊聊这个岗位吗？";
                    route.fulfill(new Route.FulfillOptions()
                            .setContentType("text/html; charset=utf-8")
                            .setBody("""
                                    <html><head><style>
                                      .startchat-dialog .startchat-content { display:flex; width:700px; height:450px; }
                                      .startchat-dialog .startchat-content .message { height:328px; }
                                      .startchat-dialog .startchat-content .message-list { height:100%; }
                                    </style></head><body>
                                      <div class="job-op"><a id="chatBtn" class="btn-startchat" href="javascript:;">立即沟通</a></div>
                                      <div id="mount"></div>
                                      <script>
                                        window.__sendClicks = 0;
                                        document.getElementById('chatBtn').addEventListener('click', () => {
                                          document.getElementById('chatBtn').textContent = '继续沟通';
                                          document.getElementById('mount').innerHTML = `
                                            <div class="dialog-wrap startchat-dialog">
                                              <div class="dialog-container">
                                                <div class="dialog-title"><div class="startchat-title">张先生 · 某科技</div><i class="icon-close"></i></div>
                                                <div class="startchat-content">
                                                  <div class="left">
                                                    <div class="message"><ul class="message-list">
                                                      <li class="message-item"><span class="status success">已发送</span><p class="text">__AUTO_TEXT__</p></li>
                                                    </ul></div>
                                                    <div class="edit-area">
                                                      <textarea class="input-area" placeholder="请简短描述您的问题"></textarea>
                                                      <div class="send-message disable">发送</div>
                                                    </div>
                                                  </div>
                                                  <div class="right"><div class="title">订阅回复消息</div></div>
                                                </div>
                                              </div>
                                            </div>`;
                                          const ta = document.querySelector('.input-area');
                                          const btn = document.querySelector('.send-message');
                                          ta.addEventListener('input', () => {
                                            if (ta.value.trim()) btn.classList.remove('disable');
                                            else btn.classList.add('disable');
                                          });
                                          btn.addEventListener('click', () => {
                                            window.__sendClicks++;
                                            fetch('https://www.zhipin.com/__test_send_click?page=' + encodeURIComponent(location.pathname)).catch(() => {});
                                            const val = ta.value.trim();
                                            if (!val) return;
                                            const li = document.createElement('li');
                                            li.className = 'message-item';
                                            li.innerHTML = '<span class="status success">已发送</span><p class="text"></p>';
                                            li.querySelector('p.text').textContent = val;
                                            document.querySelector('.startchat-content .message > .message-list').appendChild(li);
                                            ta.value = '';
                                          });
                                        });
                                      </script>
                                    </body></html>
                                    """.replace("__AUTO_TEXT__", autoText)));
                } else {
                    route.fulfill(new Route.FulfillOptions()
                            .setContentType("text/html; charset=utf-8")
                            .setBody("<html><body><div>other</div></body></html>"));
                }
            });

            // 1. 详情页真实 startchat-dialog：发送中 -> 已发送（无 .item-myself）
            Page dialogPage = context.newPage();
            try {
                dialogPage.navigate("https://www.zhipin.com/job_detail/startchat-real.html");
                String greeting = "您好，我对贵司这个岗位非常感兴趣，期待进一步沟通！";
                Boss.TextReceipt baseline = Boss.ownTextReceipt(dialogPage, greeting);
                assertNotNull(baseline);
                assertTrue(baseline.rootFound(), "startchat-dialog 空列表必须命中容器");
                assertEquals("startchat_dialog", baseline.chatUi());
                assertEquals(0, baseline.count());

                // 模拟 Boss main.js: 先插入 status.sending，150ms 后在 CHAT_SEND_TEXT 回调切为 status.success
                dialogPage.evaluate("""
                        msg => {
                          const list = document.querySelector('.startchat-content .message > .message-list');
                          const li = document.createElement('li');
                          li.className = 'message-item';
                          li.innerHTML = '<span class="status sending">发送中</span><p class="text"></p>';
                          li.querySelector('p.text').textContent = msg;
                          list.appendChild(li);
                          setTimeout(() => {
                            li.id = 'mid-1001';
                            const st = li.querySelector('.status');
                            st.classList.remove('sending');
                            st.classList.add('success');
                            st.textContent = '已发送';
                          }, 150);
                        }
                        """, greeting);
                Boss.TextReceipt midSending = Boss.ownTextReceipt(dialogPage, greeting);
                assertNotNull(midSending);
                assertFalse(midSending.delivered(), "发送中阶段绝不能提前判已发送");
                assertTrue(midSending.sending());

                Boss.TextReceiptWaitResult ok = Boss.awaitTextReceiptWithDiag(dialogPage, greeting, baseline);
                assertTrue(ok.delivered(), "startchat-dialog 切为 span.status.success「已发送」后必须识别成功");
                assertEquals("delivered", ok.reason());
                assertEquals("startchat_dialog", ok.lastReceipt().chatUi());
                assertEquals("sent", ok.lastReceipt().statusBucket());
                assertEquals(1, ok.lastReceipt().count());

                // 2. 已有同文案自动打招呼（count=1）时，再发一条显式失败（span.status.error「失败」）-> 提前中止且保持未确认
                Boss.TextReceipt baseline2 = Boss.ownTextReceipt(dialogPage, greeting);
                assertEquals(1, baseline2.count());
                dialogPage.evaluate("""
                        msg => {
                          const list = document.querySelector('.startchat-content .message > .message-list');
                          const li = document.createElement('li');
                          li.className = 'message-item';
                          li.innerHTML = '<span class="status sending">发送中</span><p class="text"></p>';
                          li.querySelector('p.text').textContent = msg;
                          list.appendChild(li);
                          setTimeout(() => {
                            const st = li.querySelector('.status');
                            st.classList.remove('sending');
                            st.classList.add('error');
                            st.textContent = '失败';
                          }, 120);
                        }
                        """, greeting);
                long failStartNs = System.nanoTime();
                Boss.TextReceiptWaitResult errRes = Boss.awaitTextReceiptWithDiag(dialogPage, greeting, baseline2);
                long failElapsedMs = (System.nanoTime() - failStartNs) / 1_000_000L;
                assertFalse(errRes.delivered(), "startchat-dialog 显式 error 失败态绝不能误判成功");
                assertEquals("explicit_failed", errRes.reason());
                assertEquals("failed", errRes.lastReceipt().statusBucket());
                assertTrue(failElapsedMs < 3_000L, "命中显式失败态应提前退出轮询而非死等 6 秒，实际耗时=" + failElapsedMs + "ms");
            } finally {
                dialogPage.close();
            }

            // 3. 完整聊天页 /web/geek/chat：多行 <br> + 伪元素 ::after「送达」+ clearRouteQuery 清参 + 气泡内 .status-read「已读」+ 隐藏节点过滤
            Page fullPage = context.newPage();
            try {
                fullPage.navigate("https://www.zhipin.com/web/geek/chat?id=encBoss123");
                String multiLine = "您好！\n看到贵司在招岗位，过往经历很匹配。";
                Boss.TextReceipt baseFull = Boss.ownTextReceipt(fullPage, multiLine);
                assertNotNull(baseFull);
                assertEquals("full_chat", baseFull.chatUi());
                assertEquals(0, baseFull.count());

                fullPage.evaluate("""
                        () => {
                          window.history.replaceState(null, '', '/web/geek/chat');
                          const ul = document.querySelector('.chat-message .im-list');
                          const li = document.createElement('li');
                          li.className = 'message-item item-myself';
                          li.innerHTML = '<div class="message-content"><p class="text">您好！<br>看到贵司在招岗位，过往经历很匹配。</p><i class="status-delivery pseudo-del"></i></div>';
                          ul.appendChild(li);
                        }
                        """);
                Boss.TextReceiptWaitResult fullOk = Boss.awaitTextReceiptWithDiag(fullPage, multiLine, baseFull);
                assertTrue(fullOk.delivered(), "多行 <br> + 伪元素「送达」+ clearRouteQuery 清参必须识别成功");
                assertEquals("delivered", fullOk.lastReceipt().statusBucket());

                // 气泡内 .status-read「已读」（不能污染正文比对，且必须识别已读）
                Boss.TextReceipt baseRead = Boss.ownTextReceipt(fullPage, "简历已发您参考");
                fullPage.evaluate("""
                        () => {
                          const ul = document.querySelector('.chat-message .im-list');
                          const li = document.createElement('li');
                          li.className = 'message-item item-myself';
                          li.innerHTML = '<div class="message-content"><i class="status-read">已读</i><p class="text">简历已发您参考</p></div>';
                          ul.appendChild(li);
                        }
                        """);
                Boss.TextReceiptWaitResult readOk = Boss.awaitTextReceiptWithDiag(fullPage, "简历已发您参考", baseRead);
                assertTrue(readOk.delivered(), "气泡内 .status-read「已读」必须先从正文剥离并识别为已读回执");
                assertEquals("read", readOk.lastReceipt().statusBucket());

                // 隐藏的送达节点不得伪造成功
                Boss.TextReceipt baseHidden = Boss.ownTextReceipt(fullPage, "隐藏状态测试");
                fullPage.evaluate("""
                        () => {
                          const ul = document.querySelector('.chat-message .im-list');
                          const li = document.createElement('li');
                          li.className = 'message-item item-myself';
                          li.innerHTML = '<div class="message-content"><p class="text">隐藏状态测试</p></div><span class="status-delivery" style="display:none">送达</span>';
                          ul.appendChild(li);
                        }
                        """);
                Boss.TextReceipt hiddenState = Boss.ownTextReceipt(fullPage, "隐藏状态测试");
                assertNotNull(hiddenState);
                assertFalse(hiddenState.delivered(), "display:none 的隐藏送达节点绝不能判为已送达");

                // 独立验收 P1 反例：正文 .message-content 内含纯 <span>已发送</span> 且无平台状态节点 -> 绝不能误判已发送
                fullPage.evaluate("""
                        () => {
                          const ul = document.querySelector('.chat-message .im-list');
                          const li = document.createElement('li');
                          li.className = 'message-item item-myself';
                          li.innerHTML = '<div class="message-content"><span>已发送</span></div>';
                          ul.appendChild(li);
                        }
                        """);
                Boss.TextReceipt bodyWordOnly = Boss.ownTextReceipt(fullPage, "已发送");
                assertNotNull(bodyWordOnly);
                assertFalse(bodyWordOnly.delivered(), "正文容器内无状态类名的 <span>已发送</span> 绝不能被误认成平台送达状态");

                // 独立验收 P1 反例：带历史日期时间戳的旧消息不得认成本次发送成功
                fullPage.evaluate("""
                        () => {
                          const ul = document.querySelector('.chat-message .im-list');
                          const li = document.createElement('li');
                          li.className = 'message-item item-myself';
                          li.innerHTML = '<span class="message-time">昨天 18:20</span><div class="message-content"><p class="text">历史同文招呼语</p></div><span class="status-delivery">送达</span>';
                          ul.appendChild(li);
                        }
                        """);
                Boss.TextReceipt histDated = Boss.ownTextReceipt(fullPage, "历史同文招呼语");
                assertNotNull(histDated);
                assertFalse(histDated.delivered(), "带「昨天」历史时间戳的消息绝不能判为本次新发送成功");

                // 独立验收 P0 反例 1a：?id=bossA 切到 ?id=bossB 且 B 存在同文已送达消息 -> 必须判 url_changed 拒绝确认
                fullPage.navigate("https://www.zhipin.com/web/geek/chat?id=bossA");
                Boss.TextReceipt baseSwitchUrl = Boss.ownTextReceipt(fullPage, "跨会话反例招呼语");
                fullPage.evaluate("""
                        () => {
                          window.history.replaceState(null, '', '/web/geek/chat?id=bossB');
                          const ul = document.querySelector('.chat-message .im-list');
                          const li = document.createElement('li');
                          li.className = 'message-item item-myself';
                          li.innerHTML = '<div class="message-content"><p class="text">跨会话反例招呼语</p></div><span class="status-delivery">送达</span>';
                          ul.appendChild(li);
                        }
                        """);
                Boss.TextReceiptWaitResult switchUrlRes = Boss.awaitTextReceiptWithDiag(fullPage, "跨会话反例招呼语", baseSwitchUrl);
                assertFalse(switchUrlRes.delivered(), "?id=bossA 切到 ?id=bossB 绝不能误判发送成功");
                assertEquals("url_changed", switchUrlRes.reason());

                // 独立验收二轮 P0 反例：联系人不变，但发送后左侧 .friend-content.selected 预览与时间以及右侧活跃度均刷新 -> 绝不能误判 session_changed
                fullPage.navigate("https://www.zhipin.com/web/geek/chat");
                Boss.TextReceipt basePreviewChange = Boss.ownTextReceipt(fullPage, "同联系人更新预览测试");
                assertNotNull(basePreviewChange);
                assertFalse(basePreviewChange.sessionHash().isBlank());
                fullPage.evaluate("""
                        () => {
                          document.querySelector('.friend-content.selected .last-msg-text').textContent = '[送达] 同联系人更新预览测试';
                          document.querySelector('.friend-content.selected .time').textContent = '14:21';
                          document.querySelector('.chat-conversation .base-info .active-time').textContent = '在线';
                          const ul = document.querySelector('.chat-message .im-list');
                          const li = document.createElement('li');
                          li.className = 'message-item item-myself';
                          li.innerHTML = '<div class="message-content"><p class="text">同联系人更新预览测试</p></div><span class="status-delivery">送达</span>';
                          ul.appendChild(li);
                        }
                        """);
                Boss.TextReceiptWaitResult previewOk = Boss.awaitTextReceiptWithDiag(fullPage, "同联系人更新预览测试", basePreviewChange);
                assertTrue(previewOk.delivered(), "同一联系人发送后更新左侧预览、时间或活跃状态时，sessionHash 必须保持稳定并确认送达");

                // 仅存在左侧 .friend-content.selected（无右侧 base-info）时，仅更新预览与时间仍应保持哈希稳定，切联系人则拦截
                fullPage.navigate("https://www.zhipin.com/web/geek/chat-sidebar-only");
                Boss.TextReceipt baseSidebarOnly = Boss.ownTextReceipt(fullPage, "仅左侧选中项测试");
                assertNotNull(baseSidebarOnly);
                assertFalse(baseSidebarOnly.sessionHash().isBlank());
                fullPage.evaluate("""
                        () => {
                          document.querySelector('.friend-content.selected .last-msg-text').textContent = '[送达] 仅左侧选中项测试';
                          document.querySelector('.friend-content.selected .time').textContent = '14:22';
                          const ul = document.querySelector('.chat-message .im-list');
                          const li = document.createElement('li');
                          li.className = 'message-item item-myself';
                          li.innerHTML = '<div class="message-content"><p class="text">仅左侧选中项测试</p></div><span class="status-delivery">送达</span>';
                          ul.appendChild(li);
                        }
                        """);
                Boss.TextReceiptWaitResult sidebarOk = Boss.awaitTextReceiptWithDiag(fullPage, "仅左侧选中项测试", baseSidebarOnly);
                assertTrue(sidebarOk.delivered(), "兜底仅读左侧选中项时，剥离预览与时间后仍必须放行同联系人发送");

                Boss.TextReceipt baseSidebarSwitch = Boss.ownTextReceipt(fullPage, "仅左侧切人测试");
                fullPage.evaluate("""
                        () => {
                          document.querySelector('.friend-content.selected .name-text').textContent = '刘先生';
                          const ul = document.querySelector('.chat-message .im-list');
                          const li = document.createElement('li');
                          li.className = 'message-item item-myself';
                          li.innerHTML = '<div class="message-content"><p class="text">仅左侧切人测试</p></div><span class="status-delivery">送达</span>';
                          ul.appendChild(li);
                        }
                        """);
                Boss.TextReceiptWaitResult sidebarSwitched = Boss.awaitTextReceiptWithDiag(fullPage, "仅左侧切人测试", baseSidebarSwitch);
                assertFalse(sidebarSwitched.delivered(), "兜底左侧选中项真正切换招聘者姓名时必须判 session_changed");
                assertEquals("session_changed", sidebarSwitched.reason());

                // 独立验收 P0 反例 1b：URL 停在 /web/geek/chat（清参或同无参路径）但会话头由招聘者 A 切到招聘者 B -> 必须判 session_changed 拒绝确认
                fullPage.navigate("https://www.zhipin.com/web/geek/chat?id=bossA");
                Boss.TextReceipt baseSwitchSession = Boss.ownTextReceipt(fullPage, "同路径切人反例");
                fullPage.evaluate("""
                        () => {
                          window.history.replaceState(null, '', '/web/geek/chat');
                          document.querySelector('.chat-conversation .base-info .name-text').textContent = '招聘者B';
                          document.querySelector('.chat-conversation .base-info .company-name').textContent = '公司B';
                          const ul = document.querySelector('.chat-message .im-list');
                          const li = document.createElement('li');
                          li.className = 'message-item item-myself';
                          li.innerHTML = '<div class="message-content"><p class="text">同路径切人反例</p></div><span class="status-delivery">送达</span>';
                          ul.appendChild(li);
                        }
                        """);
                Boss.TextReceiptWaitResult switchSessRes = Boss.awaitTextReceiptWithDiag(fullPage, "同路径切人反例", baseSwitchSession);
                assertFalse(switchSessRes.delivered(), "清参同时切换聊天对象（base-info 变更）绝不能误判发送成功");
                assertEquals("session_changed", switchSessRes.reason());

                // 独立验收三轮反例：保留原有末条消息及 data-mid 不变，仅顶部插入「昨天」历史同文消息 -> 不得增加有效计数，也不得误判新增成功
                fullPage.navigate("https://www.zhipin.com/web/geek/chat");
                fullPage.evaluate("""
                        () => {
                          const ul = document.querySelector('.chat-message .im-list');
                          const li = document.createElement('li');
                          li.className = 'message-item item-myself';
                          li.setAttribute('data-mid', 'tail-mid-200');
                          li.innerHTML = '<div class="message-content"><p class="text">顶部补载历史反例</p></div><span class="status-delivery">送达</span>';
                          ul.appendChild(li);
                        }
                        """);
                Boss.TextReceipt basePrepend = Boss.ownTextReceipt(fullPage, "顶部补载历史反例");
                assertNotNull(basePrepend);
                assertEquals(1, basePrepend.count());
                assertFalse(basePrepend.lastMsgId().isBlank());
                fullPage.evaluate("""
                        () => {
                          const ul = document.querySelector('.chat-message .im-list');
                          const hist = document.createElement('li');
                          hist.className = 'message-item item-myself';
                          hist.setAttribute('data-mid', 'hist-mid-100');
                          hist.innerHTML = '<span class="message-time">昨天 10:00</span><div class="message-content"><p class="text">顶部补载历史反例</p></div><span class="status-read">已读</span>';
                          ul.insertBefore(hist, ul.firstChild);
                        }
                        """);
                Boss.TextReceipt afterHistPrepend = Boss.ownTextReceipt(fullPage, "顶部补载历史反例");
                assertNotNull(afterHistPrepend);
                assertEquals(1, afterHistPrepend.count(), "顶部补载的「昨天」历史同文消息绝不能计入有效匹配数");
                assertFalse(Boss.isNewTailTextMessage(basePrepend, afterHistPrepend));
                // 即使顶部插入一条无日期标记的同文旧消息，只要末条 data-mid 仍是 tail-mid-200，也必须拦截
                fullPage.evaluate("""
                        () => {
                          const ul = document.querySelector('.chat-message .im-list');
                          const oldUndated = document.createElement('li');
                          oldUndated.className = 'message-item item-myself';
                          oldUndated.setAttribute('data-mid', 'old-mid-150');
                          oldUndated.innerHTML = '<div class="message-content"><p class="text">顶部补载历史反例</p></div><span class="status-read">已读</span>';
                          ul.insertBefore(oldUndated, ul.firstChild);
                        }
                        """);
                Boss.TextReceipt afterUndatedPrepend = Boss.ownTextReceipt(fullPage, "顶部补载历史反例");
                assertNotNull(afterUndatedPrepend);
                assertEquals(basePrepend.lastMsgId(), afterUndatedPrepend.lastMsgId());
                assertFalse(Boss.isNewTailTextMessage(basePrepend, afterUndatedPrepend), "末条 data-mid 未变化时，顶部补载任何同文消息都绝不能误判新增");

                // 独立验收四轮轻量补口：「继续沟通」完整聊天页初始为空、320ms 后才加载出同日旧同文 -> 发送前短等应将其吸收进基线
                fullPage.evaluate("""
                        () => {
                          const ul = document.querySelector('.chat-message .im-list');
                          ul.innerHTML = '';
                          setTimeout(() => {
                            const li = document.createElement('li');
                            li.className = 'message-item item-myself';
                            li.setAttribute('data-mid', 'hist-late-320');
                            li.innerHTML = '<div class="message-content"><p class="text">空列表晚到旧同文</p></div><span class="status-delivery">送达</span>';
                            ul.appendChild(li);
                          }, 320);
                        }
                        """);
                Boss.TextReceipt emptyBase = Boss.ownTextReceipt(fullPage, "空列表晚到旧同文");
                assertNotNull(emptyBase);
                assertEquals(0, emptyBase.ownCount());
                Boss.TextReceipt waitedBase = Boss.awaitFullChatHistoryBaselineIfEmpty(fullPage, "空列表晚到旧同文", emptyBase);
                assertEquals(1, waitedBase.ownCount(), "继续沟通空列表等待 1s 内应吸收 320ms 晚到的历史记录");
                assertEquals(1, waitedBase.count());
                assertFalse(waitedBase.lastMsgId().isBlank());
                assertFalse(Boss.isNewTailTextMessage(waitedBase, Boss.ownTextReceipt(fullPage, "空列表晚到旧同文")),
                        "历史消息吸收进基线后，无新增气泡不得判为本次发送成功");

                // 跨路径跳往登录页必须立刻判 url_changed 中止
                Boss.TextReceipt baseNav = Boss.ownTextReceipt(fullPage, "跳页测试");
                fullPage.navigate("https://www.zhipin.com/web/user/");
                Boss.TextReceiptWaitResult navRes = Boss.awaitTextReceiptWithDiag(fullPage, "跳页测试", baseNav);
                assertFalse(navRes.delivered());
                assertEquals("url_changed", navRes.reason());
            } finally {
                fullPage.close();
            }

            // 4. 独立验收 P0（方案 A）：Boss 建会话自动发同文案问候时跳过二次发送；文案不同时仍补发择栖开场白
            Page hostPage = context.newPage();
            try {
                BossService bossSvc = mock(BossService.class);
                Boss boss = new Boss(bossSvc, null, null);
                BossConfig cfg = new BossConfig();
                cfg.setSayHi("您好，我对贵司这个岗位非常感兴趣，期待进一步沟通！");
                cfg.setSendImgResume(false);
                cfg.setAllowRepeatChat(false);
                boss.setConfig(cfg);
                boss.setPage(hostPage);

                BossJobDataEntity sameJob = new BossJobDataEntity();
                sameJob.setId(501L);
                sameJob.setEncryptId("sameAuto1");
                sameJob.setCompanyName("测试企A");
                sameJob.setJobName("后端实习生");
                sameJob.setJobUrl("https://www.zhipin.com/job_detail/autogreet-same.html");
                java.util.concurrent.atomic.AtomicInteger sameClickCount = new java.util.concurrent.atomic.AtomicInteger(0);
                java.util.concurrent.atomic.AtomicInteger diffClickCount = new java.util.concurrent.atomic.AtomicInteger(0);
                java.util.concurrent.atomic.AtomicInteger sendingClickCount = new java.util.concurrent.atomic.AtomicInteger(0);
                java.util.concurrent.atomic.AtomicInteger onFocusClickCount = new java.util.concurrent.atomic.AtomicInteger(0);
                java.util.concurrent.atomic.AtomicInteger slowTimeoutClickCount = new java.util.concurrent.atomic.AtomicInteger(0);
                java.util.concurrent.atomic.AtomicInteger fullOldClickCount = new java.util.concurrent.atomic.AtomicInteger(0);
                context.route("https://www.zhipin.com/__test_send_click**", r -> {
                    String u = r.request().url();
                    if (u.contains("autogreet-same")) sameClickCount.incrementAndGet();
                    if (u.contains("autogreet-diff")) diffClickCount.incrementAndGet();
                    if (u.contains("autogreet-sending")) sendingClickCount.incrementAndGet();
                    if (u.contains("autogreet-onfocus")) onFocusClickCount.incrementAndGet();
                    if (u.contains("autogreet-slow-timeout")) slowTimeoutClickCount.incrementAndGet();
                    if (u.contains("full-existing-old")) fullOldClickCount.incrementAndGet();
                    r.fulfill(new Route.FulfillOptions().setStatus(200).setBody("ok"));
                });
                Boss.SingleDeliverResult sameRes = boss.deliverSingleJobWithResult(
                        sameJob, cfg.getSayHi(), false, false, null, null, null);
                assertTrue(sameRes.success(), "平台已自动发同文案问候时应直接判成功，不再重复发送");
                assertFalse(sameRes.unconfirmed());
                assertEquals(0, sameClickCount.get(), "平台已自动发同文案问候时，发送按钮必须被点击 0 次");
                verify(bossSvc).updateDeliveryStatus(eq("sameAuto1"), isNull(), eq("已投递"));

                // 独立验收二轮 P1：轻聊同文问候处于发送中（450ms 后变为已发送）-> 等待后直接去重，0 次额外点击
                BossJobDataEntity sendingJob = new BossJobDataEntity();
                sendingJob.setId(503L);
                sendingJob.setEncryptId("sendingAuto3");
                sendingJob.setCompanyName("测试企C");
                sendingJob.setJobName("Java开发");
                sendingJob.setJobUrl("https://www.zhipin.com/job_detail/autogreet-sending.html");
                Boss.SingleDeliverResult sendingRes = boss.deliverSingleJobWithResult(
                        sendingJob, cfg.getSayHi(), false, false, null, null, null);
                assertTrue(sendingRes.success(), "同文自动问候在发送中且 450ms 后送达时，应等待确认并判成功");
                assertEquals(0, sendingClickCount.get(), "同文自动问候发送中变送达后，绝不能额外补发点击");

                // 独立验收二轮 P1：轻聊同文问候在输入框聚焦后才出现 -> 点击前复检捕获并去重，0 次额外点击
                BossJobDataEntity onFocusJob = new BossJobDataEntity();
                onFocusJob.setId(504L);
                onFocusJob.setEncryptId("onFocusAuto4");
                onFocusJob.setCompanyName("测试企D");
                onFocusJob.setJobName("后端工程");
                onFocusJob.setJobUrl("https://www.zhipin.com/job_detail/autogreet-onfocus.html");
                Boss.SingleDeliverResult onFocusRes = boss.deliverSingleJobWithResult(
                        onFocusJob, cfg.getSayHi(), false, false, null, null, null);
                assertTrue(onFocusRes.success(), "聚焦输入框后才出现的同文自动问候应被点击前复检捕获并判成功");
                assertEquals(0, onFocusClickCount.get(), "聚焦后出现同文自动问候时，发送按钮必须被点击 0 次");

                // 独立验收三轮反例：同文自动问候持续 sending 超过等待窗 -> 必须转 UNCONFIRMED 禁止补发点击
                BossJobDataEntity slowTimeoutJob = new BossJobDataEntity();
                slowTimeoutJob.setId(506L);
                slowTimeoutJob.setEncryptId("slowTimeoutAuto6");
                slowTimeoutJob.setCompanyName("测试企E");
                slowTimeoutJob.setJobName("慢网测试岗");
                slowTimeoutJob.setJobUrl("https://www.zhipin.com/job_detail/autogreet-slow-timeout.html");
                Boss.SingleDeliverResult slowTimeoutRes = boss.deliverSingleJobWithResult(
                        slowTimeoutJob, cfg.getSayHi(), false, false, null, null, null);
                assertFalse(slowTimeoutRes.success(), "同文自动问候超时仍在发送中时不得判成功");
                assertTrue(slowTimeoutRes.unconfirmed(), "同文自动问候超时仍在发送中时必须转待核对（UNCONFIRMED）");
                assertEquals(0, slowTimeoutClickCount.get(), "同文自动问候超时仍在发送中时绝不能继续点击补发");

                // 独立验收二轮 P1：完整聊天页已有同文已读旧消息 -> 绝不能当成本次自动问候跳过发送，必须真实补发 1 次
                BossJobDataEntity fullOldJob = new BossJobDataEntity();
                fullOldJob.setId(505L);
                fullOldJob.setEncryptId("fullOld5");
                fullOldJob.setCompanyName("旧企");
                fullOldJob.setJobName("开发岗");
                fullOldJob.setJobUrl("https://www.zhipin.com/job_detail/full-existing-old.html");
                Boss.SingleDeliverResult fullOldRes = boss.deliverSingleJobWithResult(
                        fullOldJob, cfg.getSayHi(), false, false, null, null, null);
                assertTrue(fullOldRes.success(), "完整聊天页存在旧同文消息时，发出新消息并收到送达回执后应成功");
                assertEquals(1, fullOldClickCount.get(), "完整聊天页绝不能凭已有同文跳过发送，必须真实点击发送 1 次");

                // 文案不同（方案 A）：平台先发简短问候，择栖仍应补发定制/配置开场白并确认成功
                BossJobDataEntity diffJob = new BossJobDataEntity();
                diffJob.setId(502L);
                diffJob.setEncryptId("diffAuto2");
                diffJob.setCompanyName("测试企B");
                diffJob.setJobName("后端开发");
                diffJob.setJobUrl("https://www.zhipin.com/job_detail/autogreet-diff.html");
                Boss.SingleDeliverResult diffRes = boss.deliverSingleJobWithResult(
                        diffJob, cfg.getSayHi(), false, false, null, null, null);
                assertTrue(diffRes.success(), "方案 A 下平台问候与择栖开场白不同时应正常补发并确认回执");
                assertFalse(diffRes.unconfirmed());
                assertEquals(1, diffClickCount.get(), "方案 A 下文案不同时应正常点击发送 1 次");
                verify(bossSvc).updateDeliveryStatus(eq("diffAuto2"), isNull(), eq("已投递"));
            } finally {
                hostPage.close();
            }
        } finally {
            context.close();
        }
    }

    private static void handleMinimalTestWebSocket(java.net.Socket socket) {
        try (socket) {
            socket.setSoTimeout(5_000);
            java.io.BufferedReader reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(socket.getInputStream(), java.nio.charset.StandardCharsets.UTF_8));
            String requestLine = reader.readLine();
            if (requestLine == null) return;
            String wsKey = null;
            String line;
            while ((line = reader.readLine()) != null && !line.isEmpty()) {
                if (line.toLowerCase(java.util.Locale.ROOT).startsWith("sec-websocket-key:")) {
                    wsKey = line.substring("sec-websocket-key:".length()).trim();
                }
            }
            if (wsKey == null) return;
            java.security.MessageDigest sha1 = java.security.MessageDigest.getInstance("SHA-1");
            String accept = java.util.Base64.getEncoder().encodeToString(
                    sha1.digest((wsKey + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            java.io.OutputStream out = socket.getOutputStream();
            String handshake = "HTTP/1.1 101 Switching Protocols\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
            out.write(handshake.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            out.flush();

            if (requestLine.contains("/telemetry")) {
                byte[] payload = "ping".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                for (int i = 0; i < 3; i++) {
                    out.write(0x81);
                    out.write(payload.length);
                    out.write(payload);
                    out.flush();
                }
                Thread.sleep(2_000);
            } else if (requestLine.contains("mode=delayed-250")) {
                Thread.sleep(250);
                byte[] payload = "ready".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                out.write(0x81);
                out.write(payload.length);
                out.write(payload);
                out.flush();
                Thread.sleep(2_000);
            } else {
                // silent half-open: 保持连接打开但不发任何服务端帧
                Thread.sleep(2_500);
            }
        } catch (Exception ignored) {
        }
    }
}
