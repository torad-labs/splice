(function () {
  var transcript = document.querySelector(".se-screen");
  if (!transcript || !transcript.getAnimations) return;
  transcript.querySelector("[data-replay]").addEventListener("click", function () {
    transcript.getAnimations({ subtree: true }).forEach(function (animation) {
      animation.currentTime = 0;
      animation.play();
    });
  });
  transcript.setAttribute("data-playable", "");
})();
