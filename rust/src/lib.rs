use jni::objects::JClass;
use jni::sys::{jboolean, jfloatArray, jint, jlong};
use jni::JNIEnv;

const CS: i32 = 8;
const YMIN: i32 = -12;
const YMAX: i32 = 16;
const YH: usize = (YMAX - YMIN + 1) as usize;
const CN: usize = (CS + 2) as usize;

fn rh(x: i32, z: i32, sd: i32) -> f32 {
    let mut n = x
        .wrapping_mul(374761393)
        .wrapping_add(z.wrapping_mul(668265263))
        .wrapping_add(sd.wrapping_mul(1274126177));
    n = (n ^ (((n as u32) >> 13) as i32)).wrapping_mul(1274126177);
    n ^= ((n as u32) >> 16) as i32;
    (((n as u32) as f64) / 4294967296.0) as f32
}

fn vn(x: f32, z: f32, sd: i32) -> f32 {
    let xi = x.floor();
    let zi = z.floor();
    let xf = x - xi;
    let zf = z - zi;
    let xi = xi as i32;
    let zi = zi as i32;
    let u = xf * xf * (3.0 - 2.0 * xf);
    let v = zf * zf * (3.0 - 2.0 * zf);
    let a = rh(xi, zi, sd);
    let b = rh(xi + 1, zi, sd);
    let c = rh(xi, zi + 1, sd);
    let d = rh(xi + 1, zi + 1, sd);
    a + (b - a) * u + (c - a) * v + (a - b - c + d) * u * v
}

fn hh(sd: i32, flat: bool, x: i32, z: i32) -> i32 {
    if flat {
        return 0;
    }
    let n = vn(x as f32 / 9.0, z as f32 / 9.0, sd) * 0.7
        + vn(x as f32 / 4.0, z as f32 / 4.0, sd.wrapping_add(1)) * 0.3;
    ((n * 8.0 - 1.0).round() as i32).max(0)
}

fn cave(sd: i32, x: i32, y: i32, z: i32) -> bool {
    let xf = x as f32;
    let yf = y as f32;
    let zf = z as f32;
    vn(xf / 5.0 + yf * 0.31, zf / 5.0 - yf * 0.23, sd.wrapping_add(33)) > 0.76
        && vn(xf / 3.0 - yf * 0.4, zf / 3.0 + yf * 0.17, sd.wrapping_add(34)) > 0.5
}

fn put(vox: &mut [u8], x0: i32, z0: i32, px: i32, py: i32, pz: i32, t: u8) {
    let a = px - x0;
    let b = pz - z0;
    if a < 0 || b < 0 || a >= CN as i32 || b >= CN as i32 || py < YMIN || py > YMAX {
        return;
    }
    let k = ((a as usize) * CN + (b as usize)) * YH + (py - YMIN) as usize;
    if vox[k] == 0 {
        vox[k] = t;
    }
}

// 0 air, 1 grass, 2 dirt, 3 stone, 4 sand, 5 bedrock, 6 log, 7 leaves
fn fill_vox(sd: i32, flat: bool, feat: bool, cx: i32, cz: i32) -> Vec<u8> {
    let x0 = cx * CS - 1;
    let z0 = cz * CS - 1;
    let mut vox = vec![0u8; CN * CN * YH];
    let mut hm = vec![0i32; CN * CN];
    for i in 0..CN {
        for j in 0..CN {
            let x = x0 + i as i32;
            let z = z0 + j as i32;
            let h = hh(sd, flat, x, z);
            hm[i * CN + j] = h;
            let base = (i * CN + j) * YH;
            for y in YMIN..=h {
                let t: u8 = if y == YMIN {
                    5
                } else if y == h {
                    if h <= 1 && !flat { 4 } else { 1 }
                } else if h - y <= 3 {
                    2
                } else {
                    3
                };
                if !flat && y < h - 2 && y > YMIN + 1 && cave(sd, x, y, z) {
                    continue;
                }
                vox[base + (y - YMIN) as usize] = t;
            }
        }
    }
    if feat && !flat {
        let xe = x0 + CN as i32 + 2;
        let ze = z0 + CN as i32 + 2;
        for tx in (x0 - 2)..xe {
            for tz in (z0 - 2)..ze {
                if rh(tx, tz, sd.wrapping_add(7)) >= 0.022 {
                    continue;
                }
                if tx.abs() < 3 && tz.abs() < 3 {
                    continue;
                }
                let inside = tx >= x0 && tx < x0 + CN as i32 && tz >= z0 && tz < z0 + CN as i32;
                let th = if inside {
                    hm[((tx - x0) as usize) * CN + (tz - z0) as usize]
                } else {
                    hh(sd, flat, tx, tz)
                };
                if th <= 1 {
                    continue;
                }
                let tl = 3 + ((rh(tx, tz, sd.wrapping_add(9)) * 2.0).floor() as i32);
                let ty = th + tl;
                for k in 1..=tl {
                    put(&mut vox, x0, z0, tx, th + k, tz, 6);
                }
                for dx in -2i32..=2 {
                    for dz in -2i32..=2 {
                        for dy in -1i32..=1 {
                            if dx.abs() == 2 && dz.abs() == 2 {
                                continue;
                            }
                            if dy == 1 && (dx.abs() > 1 || dz.abs() > 1) {
                                continue;
                            }
                            if dx == 0 && dz == 0 && dy <= 0 {
                                continue;
                            }
                            put(&mut vox, x0, z0, tx + dx, ty + dy, tz + dz, 7);
                        }
                    }
                }
                put(&mut vox, x0, z0, tx, ty + 2, tz, 7);
            }
        }
    }
    vox
}

const FACES: [[[i32; 3]; 4]; 6] = [
    [[1, -1, 1], [1, -1, -1], [1, 1, -1], [1, 1, 1]],
    [[-1, -1, -1], [-1, -1, 1], [-1, 1, 1], [-1, 1, -1]],
    [[-1, 1, 1], [1, 1, 1], [1, 1, -1], [-1, 1, -1]],
    [[-1, -1, -1], [1, -1, -1], [1, -1, 1], [-1, -1, 1]],
    [[-1, -1, 1], [1, -1, 1], [1, 1, 1], [-1, 1, 1]],
    [[1, -1, -1], [-1, -1, -1], [-1, 1, -1], [1, 1, -1]],
];
const SHADE: [f32; 6] = [0.8, 0.7, 1.0, 0.5, 0.9, 0.6];

fn color(t: u8, f: usize) -> [f32; 3] {
    match t {
        1 => match f {
            2 => [0.36, 0.62, 0.22],
            3 => [0.55, 0.36, 0.2],
            _ => [0.47, 0.42, 0.22],
        },
        2 => [0.55, 0.36, 0.2],
        3 => [0.5, 0.5, 0.5],
        4 => [0.88, 0.82, 0.58],
        5 => [0.18, 0.18, 0.18],
        6 => {
            if f == 2 || f == 3 {
                [0.7, 0.58, 0.35]
            } else {
                [0.4, 0.28, 0.15]
            }
        }
        _ => [0.2, 0.5, 0.15],
    }
}

fn gen_chunk_mesh(sd: i32, flat: bool, feat: bool, cx: i32, cz: i32) -> Vec<f32> {
    let vox = fill_vox(sd, flat, feat, cx, cz);
    let mut out: Vec<f32> = Vec::with_capacity(8192);
    for i in 1..=(CS as usize) {
        for j in 1..=(CS as usize) {
            let base = (i * CN + j) * YH;
            let bxi = cx * CS - 1 + i as i32;
            let bzi = cz * CS - 1 + j as i32;
            for y in 0..YH {
                let v = vox[base + y];
                if v == 0 {
                    continue;
                }
                let nb = [
                    vox[base + CN * YH + y],
                    vox[base - CN * YH + y],
                    if y < YH - 1 { vox[base + y + 1] } else { 0 },
                    if y > 0 { vox[base + y - 1] } else { 0 },
                    vox[base + YH + y],
                    vox[base - YH + y],
                ];
                let byi = y as i32 + YMIN;
                let var = 1.0 + (rh(bxi, bzi, sd.wrapping_add(11).wrapping_add(byi)) - 0.5) * 0.16;
                for f in 0..6 {
                    if nb[f] != 0 || (y == 0 && f == 3) {
                        continue;
                    }
                    let c = color(v, f);
                    let sh = SHADE[f] * var;
                    for &k in &[0usize, 1, 2, 0, 2, 3] {
                        let o = FACES[f][k];
                        out.push(bxi as f32 + o[0] as f32 * 0.5);
                        out.push(byi as f32 + o[1] as f32 * 0.5);
                        out.push(bzi as f32 + o[2] as f32 * 0.5);
                        out.push(c[0] * sh);
                        out.push(c[1] * sh);
                        out.push(c[2] * sh);
                    }
                }
            }
        }
    }
    out
}

#[no_mangle]
pub extern "system" fn Java_com_mahir_arcraft_NativeCore_generateChunk<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    seed: jlong,
    cx: jint,
    cz: jint,
    flat: jboolean,
    feat: jboolean,
) -> jfloatArray {
    let data = gen_chunk_mesh(seed as i32, flat != 0, feat != 0, cx, cz);
    match env.new_float_array(data.len() as i32) {
        Ok(arr) => {
            let _ = env.set_float_array_region(&arr, 0, &data);
            arr.into_raw()
        }
        Err(_) => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_mahir_arcraft_NativeCore_heightAt<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    seed: jlong,
    x: jint,
    z: jint,
    flat: jboolean,
) -> jint {
    hh(seed as i32, flat != 0, x, z)
}
