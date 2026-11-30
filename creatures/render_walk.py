#!/usr/bin/env python
"""Renders one exported foal policy walking (or not) to an MP4, side view,
camera following the torso, on plain CPU MuJoCo (the browser's physics).

    MUJOCO_GL=egl uv run python render_walk.py runs/foal-walk-r4/policy_4999.onnx out.mp4 [--secs 6] [--start standing]

Prints how far he went and how he ended, so a clip comes with numbers.
"""
import argparse
import subprocess
import types

import foal.task as foal_task
import mujoco
import numpy as np
import onnxruntime as ort
from reaf.simulation.torch import math as reaf_math
import torch

ap = argparse.ArgumentParser()
ap.add_argument("policy")
ap.add_argument("out")
ap.add_argument("--secs", type=float, default=6.0)
ap.add_argument("--start", choices=["standing", "chest", "drop"], default="standing")
ap.add_argument("--seed", type=int, default=0)
ap.add_argument("--width", type=int, default=960)
ap.add_argument("--height", type=int, default=540)
args = ap.parse_args()

spec = foal_task._load_base_scene()
spec.visual.global_.offwidth = max(args.width, 640)
spec.visual.global_.offheight = max(args.height, 480)
spec.geom("ground").size = [60.0, 60.0, 0.1]   # the drawn floor (collision is infinite anyway)
spec.visual.headlight.ambient = [0.45, 0.45, 0.45]
spec.visual.headlight.diffuse = [0.7, 0.7, 0.7]
tex = spec.add_texture(name="grid", type=mujoco.mjtTexture.mjTEXTURE_2D, builtin=mujoco.mjtBuiltin.mjBUILTIN_CHECKER,
                       rgb1=[0.32, 0.42, 0.30], rgb2=[0.27, 0.36, 0.25], width=512, height=512)
mat = spec.add_material(name="grid")
mat.textures[mujoco.mjtTextureRole.mjTEXROLE_RGB] = "grid"
mat.texrepeat = [60, 60]
spec.geom("ground").material = "grid"
mj_model = spec.compile()
joint_ranges = foal_task._joint_ranges(spec)
_scale = ((joint_ranges[:, 1] - joint_ranges[:, 0]) / 2.0).numpy()
_offset = ((joint_ranges[:, 1] + joint_ranges[:, 0]) / 2.0).numpy()
_lo, _hi = joint_ranges[:, 0].numpy(), joint_ranges[:, 1].numpy()
JQ = [int(mj_model.joint(j).qposadr[0]) for j in foal_task.JOINT_NAMES]
JV = [int(mj_model.joint(j).dofadr[0]) for j in foal_task.JOINT_NAMES]
root = mj_model.joint(foal_task.ROOT_JOINT_NAME)
FQ, FV = int(root.qposadr[0]), int(root.dofadr[0])
SUB = round(foal_task._CONTROL_TIMESTEP / foal_task._SIMULATION_TIMESTEP)
FPS = round(1.0 / foal_task._CONTROL_TIMESTEP)  # one frame per control step: 50 fps

sess = ort.InferenceSession(args.policy)


OBS_N = sess.get_inputs()[0].shape[-1]
GAIT = OBS_N == 3 * foal_task.NUM_JOINTS + 6 + 2  # v5/v6: a gait clock at the end


def obs(qpos, qvel, last, t):
  quat = torch.tensor(qpos[FQ + 3:FQ + 7], dtype=torch.float32).unsqueeze(0)
  g = reaf_math.quat_rotate_inverse(quat, torch.tensor([[0.0, 0.0, -1.0]]))[0].numpy()
  parts = [qpos[JQ], qvel[JV], g, qvel[FV + 3:FV + 6], last]
  if GAIT:
    a = 2.0 * np.pi * ((t * foal_task._WALK_STRIDE_HZ) % 1.0)
    parts.append(np.array([np.sin(a), np.cos(a)]))
  return np.concatenate(parts).astype(np.float32)


def initial_state():
  torch.manual_seed(args.seed)
  qpos = torch.zeros(1, mj_model.nq)
  qvel = torch.zeros(1, mj_model.nv)
  dc = types.SimpleNamespace(sim=types.SimpleNamespace(data=types.SimpleNamespace(qpos=qpos, qvel=qvel), mj_model=mj_model))
  sf = 1.0 if args.start == "chest" else 0.0
  tf = 1.0 if args.start == "standing" else 0.0
  st = si = tt = ti = None
  if sf:
    st, si = foal_task._pose_targets(foal_task.JOINT_NAMES, joint_ranges, foal_task._STERNAL_LOWER_STRENGTH,
                                     foal_task._STERNAL_SWING_STRENGTH, direction_sign=1.0, non_leg_behavior="random")
  if tf:
    tt, ti = foal_task._pose_targets(foal_task.JOINT_NAMES, joint_ranges, foal_task._STANDING_LOWER_STRENGTH,
                                     foal_task._STANDING_SWING_STRENGTH, direction_sign=-1.0, non_leg_behavior="center")
  foal_task.reset_foal(dc, torch.ones(1, dtype=torch.bool), joint_ranges, foal_task._DROP_HEIGHT_RANGE,
                       sternal_fraction=sf, standing_fraction=tf, sternal_target=st, sternal_is_random=si,
                       standing_target=tt, standing_is_random=ti)
  return qpos[0].numpy(), qvel[0].numpy()


data = mujoco.MjData(mj_model)
data.qpos[:], data.qvel[:] = initial_state()
data.time = 0.0
mujoco.mj_forward(mj_model, data)
start_xy = data.qpos[FQ:FQ + 2].copy()

renderer = mujoco.Renderer(mj_model, height=args.height, width=args.width)
cam = mujoco.MjvCamera()
cam.type = mujoco.mjtCamera.mjCAMERA_TRACKING
cam.trackbodyid = mj_model.body("torso").id
cam.distance, cam.elevation, cam.azimuth = 3.2, -12.0, 90.0  # side view

ff = subprocess.Popen(["ffmpeg", "-v", "error", "-y", "-f", "rawvideo", "-pix_fmt", "rgb24",
                       "-s", f"{args.width}x{args.height}", "-r", str(FPS), "-i", "-",
                       "-pix_fmt", "yuv420p", "-c:v", "libx264", "-crf", "20", args.out], stdin=subprocess.PIPE)
last = np.zeros(foal_task.NUM_JOINTS, dtype=np.float32)
steps = round(args.secs * FPS)
heights = []
for _ in range(steps):
  a = sess.run(None, {"obs": obs(data.qpos, data.qvel, last, data.time).reshape(1, -1)})[0][0]
  data.ctrl[:] = np.clip(a * _scale + _offset, _lo, _hi)
  for _ in range(SUB):
    mujoco.mj_step(mj_model, data)
  last = a.astype(np.float32)
  heights.append(float(data.qpos[FQ + 2]))
  renderer.update_scene(data, cam)
  ff.stdin.write(renderer.render().tobytes())
ff.stdin.close()
ff.wait()

end_xy = data.qpos[FQ:FQ + 2]
quat = torch.tensor(data.qpos[FQ + 3:FQ + 7], dtype=torch.float32).unsqueeze(0)
up_z = float(reaf_math.quat_rotate(quat, torch.tensor([[0.0, 0.0, 1.0]]))[0, 2])
dist = float(np.linalg.norm(end_xy - start_xy))
print(f"{args.out}: {args.secs:.0f} s, start {args.start}: moved {dist:.2f} m ({dist / args.secs:.2f} m/s), "
      f"height mean {np.mean(heights):.2f} min {np.min(heights):.2f} end {heights[-1]:.2f}, up-z {up_z:.2f}")
