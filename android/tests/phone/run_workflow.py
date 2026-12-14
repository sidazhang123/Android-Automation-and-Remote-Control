"""构建独立包并在指定 Android 真机验证流程示例的图像及任务工具，不安装应用。"""
from run_matching import run_isolated


def main():
    """校验设备端测试的结束标记，任何缺失或异常均失败退出。"""
    output = run_isolated("WorkflowLab").decode("utf-8", errors="replace").strip()
    print(output)
    if not output.endswith("WORKFLOW PASS"):
        raise SystemExit("真机示例检查未通过")


if __name__ == "__main__":
    main()
