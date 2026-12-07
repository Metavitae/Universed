// A Universed letter (or the guide): a flat picture in the room. q = the corner (0..1).
attribute vec2 q;
uniform mat4 uVP; uniform mat4 uView; uniform mat4 uModel;
varying vec2 vUv; varying vec4 vClip; varying float vDepth;
void main(){
  vUv = vec2(q.x, 1.0 - q.y);
  vec4 wp = uModel * vec4(q.x - 0.5, q.y, 0.0, 1.0);
  vDepth = -(uView * wp).z;
  vClip = uVP * wp;
  gl_Position = vClip;
}
