package com.onlinejudge.leaderboard.domain;

public record ProblemState(int attempts, boolean solved, Integer solveMinute) {
}
