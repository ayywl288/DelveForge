"""在项目首次启动前初始化私有 Maven 设置。"""
import os
from pathlib import Path
import tempfile
import uuid


def prepare(state, project, template):
    if str(uuid.UUID(project)) != project:
        raise ValueError("项目 ID 无效")
    folder = state
    for name in ("projects", project, "home", ".m2"):
        folder = folder / name
        if folder.is_symlink():
            raise ValueError("项目 Maven 目录指向外部位置")
        folder.mkdir(exist_ok=True)

    target = folder / "settings.xml"
    if os.path.lexists(target):
        return
    fd, filename = tempfile.mkstemp(dir=folder, prefix=".settings-")
    staged = Path(filename)
    try:
        with os.fdopen(fd, "wb") as handle:
            handle.write(template)
        staged.chmod(0o644)
        # 发布完整文件；已有配置、链接及其权限由用户管理。
        try:
            os.link(staged, target)
        except FileExistsError:
            pass
    finally:
        staged.unlink(missing_ok=True)


if __name__ == "__main__":
    prepare(Path("/state"), os.environ["PROJECT_ID"], Path(__file__).with_name("maven-settings.xml").read_bytes())
