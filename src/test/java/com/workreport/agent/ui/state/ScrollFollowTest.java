package com.workreport.agent.ui.state;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

// The follow policy: only a user gesture moves it, a batch that was marked before the gesture
// must not scroll, and returning to the bottom resumes following.
// 跟随策略：只有用户手势能改变它；手势之前标记的批次不得滚动；回到底部才恢复跟随。
class ScrollFollowTest {

    @Test
    void aFreshConversationFollowsTheTail() {
        ScrollFollow follow = new ScrollFollow();
        assertTrue(follow.following());
        assertEquals(0, follow.pending());
        assertTrue(follow.settle(follow.mark(), 0));
    }

    @Test
    void scrollingUpPausesFollowingAndStopsTheNextBatch() {
        ScrollFollow follow = new ScrollFollow();
        follow.userScroll(400);
        assertFalse(follow.following());
        int mark = follow.mark();
        assertFalse(follow.settle(mark, 0));
    }

    @Test
    void aBatchMarkedBeforeTheGestureMustNotScroll() {
        ScrollFollow follow = new ScrollFollow();
        int mark = follow.mark();
        follow.userScroll(120);
        assertFalse(follow.settle(mark, 0), "世代变了，旧批次不许再动视图");
    }

    @Test
    void returningToTheBottomByHandResumesFollowing() {
        ScrollFollow follow = new ScrollFollow();
        follow.userScroll(300);
        follow.newContent(2);
        assertEquals(2, follow.pending());
        follow.userScroll(ScrollFollow.SLACK);
        assertTrue(follow.following(), "用户自己滚回底部就是恢复跟随");
        assertEquals(0, follow.pending());
    }

    @Test
    void aLayoutThatLeavesTheTailStopsFollowingWithoutCountingNews() {
        ScrollFollow follow = new ScrollFollow();
        boolean settle = follow.settle(follow.mark(), ScrollFollow.SLACK + 1);
        assertFalse(settle);
        assertFalse(follow.following());
        assertEquals(0, follow.pending(), "布局挪走尾巴不算用户滚动，也不算新内容");
    }

    @Test
    void newsIsOnlyCountedWhileReadingHistory() {
        ScrollFollow follow = new ScrollFollow();
        follow.newContent(1);
        assertEquals(0, follow.pending(), "跟随期间不积累角标");
        follow.userScroll(200);
        follow.newContent(1);
        follow.newContent(3);
        assertEquals(4, follow.pending());
        follow.resume();
        assertEquals(0, follow.pending());
        assertTrue(follow.following());
    }

    @Test
    void anotherConversationStartsFollowingAgain() {
        ScrollFollow follow = new ScrollFollow();
        follow.userScroll(200);
        follow.newContent(5);
        follow.reset();
        assertTrue(follow.following());
        assertEquals(0, follow.pending());
        assertTrue(follow.settle(follow.mark(), 0));
    }

    @Test
    void aSlowGestureDuringTheBatchWindowCancelsThatBatchOnly() {
        ScrollFollow follow = new ScrollFollow();
        int first = follow.mark();
        follow.userScroll(500);
        assertFalse(follow.settle(first, 0));
        // 回到最新之后的新批次可以正常跟随。
        follow.resume();
        assertTrue(follow.settle(follow.mark(), 0));
    }
}
