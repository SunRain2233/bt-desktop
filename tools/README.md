# 匹配引擎回归测试

纯 JVM 测试，不需要车机，不进 APK。

## 跑法

用工程自带的 JDK 编译 app 源码后执行：

    set J=<工作区>\_tools\jdk\bin
    set SDK=<工作区>\_tools\sdk\platforms\android-30\android.jar
    %J%\javac -source 7 -target 7 -encoding UTF-8 -bootclasspath %SDK% -classpath %SDK% -d out app\src\main\java\com\btprobe\desktop\*.java
    %J%\javac -encoding UTF-8 -classpath "out;%SDK%" -d tools\out tools\MatchRegression.java
    cd tools\out && %J%\java -classpath ".;../../out;%SDK%" MatchRegression

退出码 0 = 全部通过；结果同时写入 match_regression.txt。

## 覆盖场景

- 千古：整句推进、前半句吸附、后半句吸附、连续片段不掉位
- 重复尾行：next1 不得等于当前句
- 单字歌词：已建立位置时命中 / 未建立位置时不乱配
- 非歌词：版权提示、作词、出品；反例「我说：走吧」不得误杀
- isCreditWord：作词/词是制作信息；男/合不是
- 副歌重复：不跳段
- 标点空格差异