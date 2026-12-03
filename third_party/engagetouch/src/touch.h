// ===== touch logic =====
// Coordinates are 1280x720 whatever the render resolution.
static int t_down, t_settle, t_swiped, t_pred; static float t_x0, t_y0, t_x, t_y, t_sx, t_sy; static u64 t_p0;
#define SWIPE_Y 60.f
#define SWIPE_X 90.f

static void on_tap(float x,float y){
  tm_log2("tap",(s64)x,(s64)y); g_touch_mode=1;
  if(kh_tap(x,y)) return;                // a button prompt
  if(help_tap(x,y)) return;              // the Details cursor is up
  if(g_menu){ menu_tap(x,y); return; }   // a menu has the input: never falls through to the screen handlers (no stray A)
  screen_tap(x,y);
}

// ---- battle map camera (map_cam_ok): one finger pans, two fingers pinch (zoom) and twist (turn) ----
// Pan (t_cam 1): a drag that doesn't start on one of your units moves the camera, not the cursor: the ground that was under the
// finger stays under it (map.h pan_*: an offset on the camera's own target; the cursor, its info and a picked unit's route stay
// as they are, and the offset ends once the cursor moves to another tile).
// Pinch / twist (t_cam 10): a second finger on the battle map. App.MapCursor (singleton: get_Instance 0x211820 with the
// MethodInfo in the cell at main+0x629a8b8) +0x40 m_Rotate.x is the tilt in degrees (53 default; GetCameraTiltMin / Max
// 0x29aa1d0 / 0x29aa270, GameParam floats), and the game ties the distance to it (GetCameraDistanceMode / GetCameraTiltRate):
// lower = closer. A pinch sets a tilt target, CAM_PINCH_GAIN degrees per px of change in the fingers' distance (spreading =
// lower / closer), and the right stick's y is driven towards it each frame (cam_drive: proportional, full deflection from 8
// degrees off). A twist turns the camera: +0x44 m_Rotate.y written directly and committed (CommitCameraRotate 0x29ba590), so
// it follows the fingers smoothly instead of the stick's whole steps (TickInputRotate 0x29b9470), within the game's own limit
// (cam_yaw_limit). Each starts past its own dead zone and is re-based there, so a pinch doesn't turn and a twist doesn't zoom.
#define FISH_STICK_PX 80.f
#define FISH_DEAD 12.f
#define CAM_DEAD 30.f          // one-finger travel before a pan starts (a tap's limit)
#define CAM_PINCH_GAIN 0.12f   // degrees of tilt per px (the rate the old vertical drag had)
#define CAM_PINCH_DEAD 24.f    // px of change in the fingers' distance
#define CAM_TWIST_DEAD 8.f     // degrees of turn between the fingers
#define CAM_TWIST_SIGN 1.f     // the turn's direction against the fingers' (screen y points down)
static int t_cam; static float t_cam_tilt0, t_cam_target; static s32 g_cam_rs_y;
// ring polishing (screens.h ring_rotate): a drag turns the ring with the finger, RING_GAIN x RotateSpeed (5) = 0.5 degrees per px
#define RING_GAIN 0.1f
static float t_rx, t_ry;
// Sommie colour screen (MascotColorChangeMenu, "Control Camera" = right stick, HubMascotCamera.UpdateKey): a drag drives the
// stick with the finger's movement each frame, full deflection from 1/STICK_DRAG_GAIN px a frame
#define STICK_DRAG_GAIN 0.12f
static float t_sdx, t_sdy;
static u64 map_cursor_inst(void){ u64 cell=RD64(M(0x629a8b8)); if(!cell || !mem_ok(cell)) return 0; u64 mi=RD64(cell); if(!mi || (mi&1) || !mem_ok(mi)) return 0;
  u64 c=((u64(*)(u64))M(0x211820))(mi); return c && mem_ok(c) ? c : 0; }
static int cam_tilt(float*t){ u64 c=map_cursor_inst(); if(!c) return 0; *t=*(volatile float*)(c+0x40); return 1; }
static float yaw_get(void){ u64 c=map_cursor_inst(); return c ? RDF(c+0x44) : 0.f; }
static void yaw_set(float y){ u64 c=map_cursor_inst(); if(!c) return; *(volatile float*)(c+0x44)=y; ((void(*)(u64,u64))M(0x29ba590))(c,0); }
// the game's own turn limit: TickInputRotate steps m_Rotate.y by a GameParam float and clamps it to +-that float when a
// GameParam bool is set (GetFloat 0x2280d40 / GetBool 0x2280b20 of the string literals behind the cells at main+0x62c3b78 /
// 0x62c3b68, filled once the turn code has run); 0 until then
static int cam_yaw_limit(float*lim){ u64 cf=RD64(M(0x62c3b78)), cb=RD64(M(0x62c3b68)); if(!cf || !cb || !mem_ok(cf) || !mem_ok(cb)) return 0;
  u64 sf=RD64(cf), sb=RD64(cb); if(!sf || !sb || (sf&1) || (sb&1) || !mem_ok(sf) || !mem_ok(sb)) return 0;
  float v=((float(*)(u64,u64))M(0x2280d40))(sf,0); if(!(v>0.f)) return 0;
  *lim= (((int(*)(u64,u64))M(0x2280b20))(sb,0)&1) ? v : 360.f; return 1; }
static float f_atan2d(float y,float x){ return ((float(*)(float,float,u64))M(0x32df150))(y,x,0)*57.29578f; }   // Mathf.Atan2, degrees
static float ang_diff(float a,float b){ float d=a-b; while(d>180.f) d-=360.f; while(d<-180.f) d+=360.f; return d; }
// the battle map has the input with nothing over it: free cursor / unit picked / target select, no menu, no Details
static int map_cam_ok(void){ if(g_menu || help_active()) return 0; u64 p;
  if((p=proc_find("MapSequenceTargetSelect")) && !proc_sus(p)) return 1;
  if((p=proc_find("MapSequenceHuman")) && !proc_sus(p)) return 1;
  return 0; }
// stick deflection driving an angle error e (degrees) to 0: full from `full` degrees off, at least 0.45 (the stick's dead zone)
static float cam_drive(float e,float full){ if(e>-0.5f && e<0.5f) return 0.f; float s=e/full; if(s>1.f) s=1.f; if(s<-1.f) s=-1.f;
  if(s>0.f && s<0.45f) s=0.45f; if(s<0.f && s>-0.45f) s=-0.45f; return s; }

// ---- free-roam camera (explore fields / Somniel, App.HubCamera: hubcam() in screens.h): a drag turns it, the world follows the
// finger (as in Three Houses): drag right = turn left, drag down = camera lower. Like Three Houses the drag writes the camera's own
// eased targets each frame (no right stick, so the game's stick speed doesn't matter and nothing overshoots while the finger
// rests): HubCamera +0x98 m_AngleY (InterpolatorRotation, degrees) and +0x80 m_AngleX (InterpolatorFloat) through their
// Set(value, time) (vtable entry at klass+0x198, what SetAngleY / SetAngleX 0x2d7dcb0 / 0x2d7dcd0 call with time 0), eased over
// HUB_EASE s. Rates per px as in Three Houses (0.003 / 0.0045 rad), times Settings -> Touchscreen -> Horizontal / Vertical
// Camera Sensitivity (cam_sens_gain, opts.h: 1.5 * (v+1) / 16, the FE3H slider curve).
#define HUB_YAW_DPX 0.178f    // measured: the FE3H rate (0.1719) turned this camera ~1.9x as far per px (0.089); doubled at the user's request
#define HUB_PIT_DPX 0.1336f
#define HUB_EASE 0.15f
#define HUB_DEAD 16.f
#define HUB_PIT_MIN (-54.f)
#define HUB_PIT_MAX 54.f
static float t_hub_yawt, t_hub_pitt, t_hlx, t_hly; static s32 g_cam_rs_x;
static int hub_angles(float*yaw,float*pit){ u64 c=hubcam(); if(!c) return 0; *yaw=((float(*)(u64,u64))M(0x2d792d0))(c,0);
  u64 ax=RD64(c+0x80); if(!ax || !mem_ok(ax)) return 0; *pit=((float(*)(u64,u64))M(0x2794bc0))(ax,0); return 1; }
static void interp_set(u64 ip,float v,float t){ if(!ip || !mem_ok(ip)) return; u64 k=RD64(ip); if(!k || !mem_ok(k)) return;
  ((int(*)(u64,float,float,u64))RD64(k+0x198))(ip,v,t,RD64(k+0x1a0)); }
static void hub_drag(float x,float y){ u64 c=hubcam(); if(!c) return; float dx=x-t_hlx, dy=y-t_hly; t_hlx=x; t_hly=y;
  if(dx==0.f && dy==0.f) return;
  t_hub_yawt-=dx*HUB_YAW_DPX*cam_sens_gain(0); t_hub_pitt-=dy*HUB_PIT_DPX*cam_sens_gain(1);
  if(t_hub_pitt<HUB_PIT_MIN) t_hub_pitt=HUB_PIT_MIN; if(t_hub_pitt>HUB_PIT_MAX) t_hub_pitt=HUB_PIT_MAX;
  if(dx!=0.f) interp_set(RD64(c+0x98),t_hub_yawt,HUB_EASE); if(dy!=0.f) interp_set(RD64(c+0x80),t_hub_pitt,HUB_EASE); }
// free roam only: the Somniel / explore field's own sequence running (not suspended under an arena bout, a shop, ...)
static int hub_cam_ok(void){ u64 h; return !g_menu && !help_active() && hubcam() && (h=proc_find("HubSequence")) && !proc_sus(h); }

// fingers by id (a lifted finger's slot is taken by the next one): t_fid the first, t_fid2 the second of a pinch / twist
static s32 t_fid, t_fid2; static int t_wait_up, t_pinch, t_twist; static float t_pd0, t_pa0, t_yaw0, t_yaw_lim;
static float t_pan_gx, t_pan_gz, t_pan_ox, t_pan_oz, t_pan_h;
// a pan starts here, or goes on from here after a pinch / twist (re-anchored: the turn / tilt may have changed)
static int pan_begin(float x,float y){ if(!pan_start()) return 0; t_pan_h=pan_height(); if(!pan_ground(x,y,t_pan_h,&t_pan_gx,&t_pan_gz)) return 0;
  t_pan_ox=g_pan_ox; t_pan_oz=g_pan_oz; t_cam=1; return 1; }
static void pan_move(float x,float y){ float gx,gz; if(pan_ground(x,y,t_pan_h,&gx,&gz)) pan_to(t_pan_ox+t_pan_gx-gx,t_pan_oz+t_pan_gz-gz); }
static TouchState*t_find(TouchScreenState16*ts,int n,s32 id){ for(int i=0;i<n;i++) if((s32)ts->t[i].finger==id) return &ts->t[i]; return 0; }
static TouchState*t_other(TouchScreenState16*ts,int n){ for(int i=0;i<n;i++) if((s32)ts->t[i].finger!=t_fid && (ts->t[i].x || ts->t[i].y)) return &ts->t[i]; return 0; }
static int two_begin(float x,float y,TouchState*q){ if(!cam_tilt(&t_cam_tilt0)) return 0;
  float dx=(float)q->x-x, dy=(float)q->y-y; t_pd0=f_sqrt(dx*dx+dy*dy); t_pa0=f_atan2d(dy,dx);
  t_cam=10; t_fid2=(s32)q->finger; t_pinch=t_twist=0; t_cam_target=t_cam_tilt0; tm_log2("map camera: two fingers",(s64)t_pd0,(s64)t_pa0); return 1; }
static void two_move(float x,float y,TouchState*q){ if(!q->x && !q->y) return;   // off screen: as it was
  float dx=(float)q->x-x, dy=(float)q->y-y, d=f_sqrt(dx*dx+dy*dy), a=f_atan2d(dy,dx);
  if(!t_pinch && (d-t_pd0>CAM_PINCH_DEAD || t_pd0-d>CAM_PINCH_DEAD) && cam_tilt(&t_cam_tilt0)){ t_pinch=1; t_pd0=d; tm_log2("map camera: pinch",(s64)t_cam_tilt0,(s64)d); }
  if(t_pinch){ float t=t_cam_tilt0-(d-t_pd0)*CAM_PINCH_GAIN;
    float lo=((float(*)(u64))M(0x29aa1d0))(0), hi=((float(*)(u64))M(0x29aa270))(0); if(hi>lo){ if(t<lo) t=lo; if(t>hi) t=hi; }
    t_cam_target=t; }
  if(!t_twist){ float da=ang_diff(a,t_pa0); if((da>CAM_TWIST_DEAD || da<-CAM_TWIST_DEAD) && cam_yaw_limit(&t_yaw_lim)){
      t_twist=1; t_pa0=a; t_yaw0=yaw_get(); tm_log2("map camera: twist",(s64)t_yaw0,(s64)t_yaw_lim); } }
  if(t_twist){ float y=t_yaw0+CAM_TWIST_SIGN*ang_diff(a,t_pa0); if(y>t_yaw_lim) y=t_yaw_lim; if(y<-t_yaw_lim) y=-t_yaw_lim;
    float c=yaw_get(); if(y-c>0.05f || c-y>0.05f) yaw_set(y); } }

static void cam_frame(void){ g_cam_rs_x=g_cam_rs_y=0; if(!t_cam) return;
  if(t_cam==10){ float cur; if(!t_pinch || !cam_tilt(&cur)) return; g_cam_rs_y=(s32)(-cam_drive(t_cam_target-cur,8.f)*32000.f); return; }
  if(t_cam==3) return;   // ring polishing: the drag turns the ring itself (touch_update)
  if(t_cam==4){ float sx=t_sdx*STICK_DRAG_GAIN, sy=t_sdy*STICK_DRAG_GAIN; t_sdx=t_sdy=0.f;   // Sommie colour screen: "Control Camera"
    if(sx>1.f) sx=1.f; if(sx<-1.f) sx=-1.f; if(sy>1.f) sy=1.f; if(sy<-1.f) sy=-1.f;
    g_cam_rs_x=(s32)(-sx*32000.f); g_cam_rs_y=(s32)(sy*32000.f); return; }   // x: the view follows the finger
  if(t_cam==5){ float sx=t_sdx*STICK_DRAG_GAIN, sy=t_sdy*STICK_DRAG_GAIN; t_sdx=t_sdy=0.f;   // world map free camera: left stick
    if(sx>1.f) sx=1.f; if(sx<-1.f) sx=-1.f; if(sy>1.f) sy=1.f; if(sy<-1.f) sy=-1.f;
    g_ls_x=(s32)(-sx*32000.f); g_ls_y=(s32)(sy*32000.f); return; }   // drag right = view moves left; drag down = view moves up
  if(t_cam==6){ float sx=(t_x-t_x0)/FISH_STICK_PX, sy=(t_y-t_y0)/FISH_STICK_PX, l=f_sqrt(sx*sx+sy*sy);   // fishing: a virtual stick
    if(l*FISH_STICK_PX<FISH_DEAD){ g_ls_x=g_ls_y=0; return; } if(l>1.f){ sx/=l; sy/=l; }
    g_ls_x=(s32)(sx*32000.f); g_ls_y=(s32)(-sy*32000.f); return; }   // the finger's way: right = right, up = up
  /* t_cam 2 (free roam): touch_update writes the camera targets itself (hub_drag) */ }

// a held touch = held A (the game's own fast-forward): during an attack with Tap To Skip Off (a tap there skips with + when On),
// and through the enemy phase (MapSequence label TurnAI). Once the screen stops qualifying the hold ends for this touch, and its release
// is no tap (a long press that outlived the enemy phase must not pick a unit in the player phase)
static int t_held, t_hold_off;
static int hold_a_ok(void){ u64 ms;   // the whole enemy phase (MapSequence label 13 TurnAI; MapSequenceAI only runs in bursts), its attacks too
  if(!g_menu && (ms=proc_find("MapSequence")) && proc_label(ms)==13) return 1;
  if(proc_find("CombatSequence") || proc_find("ArenaCombatSequence")) return !g_tap_skip;
  return 0; }
// fishing (App.FishingGameSequence: the guide circle and the pull read the LEFT stick): a drag is a virtual stick, deflected by
// the finger's offset from where it touched down (full at FISH_STICK_PX), held while the finger stays there
static int fish_ok(void){ u64 f; return !g_menu && (f=proc_find("FishingGameSequence")) && !proc_sus(f); }
// Profile Card stamps (ProfileCardStampMenu, screens.h stamp_goto): a drag that starts on the card carries the cursor with the
// finger (t_cam 8). In Hand mode (2) it first presses A where it started (picks up the stamp there, the mode turns HoldHand 1) and
// waits for that before following; lifting the finger in Stamp (0) / HoldHand (1) mode presses A (stamps / puts the stamp down)
static int t_stamp_wait;
static u64 stamp_proc(void){ u64 p=proc_find("ProfileCardStampMenu"); return p && !proc_sus(p) ? p : 0; }
static void touch_release(void);
// the touch ends without being a tap (and without ending a unit drag: nothing to end): nothing more until every finger is up
static void touch_abort(void){ t_down=0; g_hold=0; t_cam=0; g_cam_rs_x=g_cam_rs_y=0; t_wait_up=1; }
static void touch_update(TouchScreenState16*ts){
  int n=ts->count; if(n<0) n=0; if(n>16) n=16;
  if(t_wait_up){ if(!n) t_wait_up=0; return; }
  if(n>0){
    TouchState*p= t_down ? t_find(ts,n,t_fid) : &ts->t[0];
    if(!p){   // the first finger lifted while another is down: the pinch / twist goes on as a pan with the other; else it ends here
      TouchState*q= t_cam==10 ? t_find(ts,n,t_fid2) : 0;
      if(q){ t_fid=t_fid2; t_cam=0; if(!(q->x || q->y) || !pan_begin((float)q->x,(float)q->y)) touch_abort(); else { t_x=(float)q->x; t_y=(float)q->y; } return; }
      touch_release(); t_wait_up=1; return; }
    float x=(float)p->x, y=(float)p->y;
    if(!t_down){ t_fid=(s32)p->finger; g_touch_mode=1; t_down=1; t_settle=2; t_swiped=0; t_cam=0; t_held=0; t_hold_off=0; t_p0=g_poll; t_x0=t_x=t_sx=x; t_y0=t_y=t_sy=y; return; }
    if(!t_hold_off){ if(hold_a_ok()){ if(!t_held) tm_log2("hold A",0,0); t_held=1; g_hold=BTN_A; } else if(t_held){ t_hold_off=1; g_hold=0; tm_log2("hold A: off",0,0); } }
    if(t_settle>0){ t_settle--; t_x0=t_x=t_sx=x; t_y0=t_y=t_sy=y; return; }
    if(x==0.f && y==0.f){ x=t_x; y=t_y; }   // dragged off screen: still held, reported at (0,0)
    t_x=x; t_y=y;
    // battle map: a second finger pinches / twists (not during a unit drag); when it lifts, the first one pans from where it is
    if(t_cam==10){ TouchState*q=t_find(ts,n,t_fid2); if(q) two_move(x,y,q); else { t_cam=0; if(!pan_begin(x,y)) touch_abort(); } return; }
    if(n>=2 && !g_menu && (t_cam==0 || t_cam==1) && map_cam_ok()){ TouchState*q=t_other(ts,n); if(q && two_begin(x,y,q)) return; }
    if(!g_menu){ float dx=x-t_x0, dy=y-t_y0;
      // Somniel: a drag that starts on one of your units moves that unit (screens.h feh_drag_*), not the camera. Same distance
      // as a tap's limit (30 px), so a tap that wobbles stays a tap
      if(!t_cam && dx*dx+dy*dy>30.f*30.f && feh_drag_start(t_x0,t_y0)) t_cam=9;
      if(t_cam==9){ feh_drag_move(x,y); return; }
      if(!t_cam && dx*dx+dy*dy>CAM_DEAD*CAM_DEAD && map_cam_ok() && pan_begin(t_x0,t_y0)) tm_log2("map pan",(s64)t_x0,(s64)t_y0);
      if(t_cam==1){ pan_move(x,y); return; }
      if(!t_cam && dx*dx+dy*dy>FISH_DEAD*FISH_DEAD && fish_ok()){ t_cam=6; tm_log2("fishing stick",0,0); }
      if(t_cam==6) return;
      { u64 sp; if(!t_cam && dx*dx+dy*dy>HUB_DEAD*HUB_DEAD && (sp=stamp_proc()) && stamp_on_card(sp,t_x0,t_y0)){
          t_cam=8; t_stamp_wait=0; int md=RDS32(sp+0xc8); stamp_goto(sp,t_x0,t_y0);
          if(md==2){ press(BTN_A); t_stamp_wait=8; } tm_log2("stamp drag, mode",md,0); } }
      if(t_cam==8){ u64 sp=stamp_proc(); if(!sp) return;
        if(t_stamp_wait>0){ t_stamp_wait--; if(RDS32(sp+0xc8)!=1) return; t_stamp_wait=0; tm_log2("stamp drag: picked up",0,0); }
        stamp_goto(sp,x,y); return; }
      if(!t_cam && dx*dx+dy*dy>HUB_DEAD*HUB_DEAD && hub_cam_ok() && hub_angles(&t_hub_yawt,&t_hub_pitt)){
        t_cam=2; t_hlx=t_x0; t_hly=t_y0; tm_log2("hub camera",(s64)t_hub_yawt,(s64)t_hub_pitt); }
      if(!t_cam && dx*dx+dy*dy>HUB_DEAD*HUB_DEAD && (proc_find("MascotColorChangeMenu") || proc_find("CombatSequence") || proc_find("ArenaCombatSequence") || proc_find("UnitInfoSequence") || proc_find("AnimalAccessSequence")
         || proc_find("AccessoryShopBuyRootProc") || proc_find("AccessoryShopChangeRootProc"))){
        t_cam=4; t_rx=x; t_ry=y; t_sdx=t_sdy=0.f; tm_log2("stick camera",0,0); }   // Sommie colour screen / battle animation / observing an animal ("R View") / boutique "+ View"
      if(t_cam==4){ t_sdx+=x-t_rx; t_sdy+=y-t_ry; t_rx=x; t_ry=y; return; }
      // world map free camera (Gmap...GmapFreeCameraSequence: TryLRMove / TryUDMove read the LEFT stick): the map follows the finger;
      // the wyvern ride's aim too (DragonRideCamera.UpdateCameraParam_Key reads the left stick into m_AngleX / Y)
      if(!t_cam && dx*dx+dy*dy>HUB_DEAD*HUB_DEAD){ u64 fc=proc_find("GmapFreeCameraSequence"); if(!fc) fc=proc_find("DragonRideGameSequence");
        if(fc && !proc_sus(fc)){ t_cam=5; t_rx=x; t_ry=y; t_sdx=t_sdy=0.f; tm_log2("world map / wyvern camera",0,0); } }
      if(t_cam==5){ t_sdx+=x-t_rx; t_sdy+=y-t_ry; t_rx=x; t_ry=y; return; }
      // the world map itself (GmapSequence idle, label 7 / 8): the camera stays on Alear there, only the free camera (ZL) looks
      // around: a drag presses ZL and pans once GmapFreeCameraSequence runs (t_cam 7 waits for it; a tap leaves it, screens.h)
      if(!t_cam && dx*dx+dy*dy>HUB_DEAD*HUB_DEAD){ u64 g=proc_find("GmapSequence"); int lb= g ? proc_label(g) : -1;
        if(g && !proc_sus(g) && (lb==7 || lb==8)){ t_cam=7; q_push(BTN_ZL,2,2); tm_log2("world map: free camera",0,0); } }
      if(t_cam==7){ u64 fc=proc_find("GmapFreeCameraSequence"); if(fc && !proc_sus(fc)){ t_cam=5; t_rx=x; t_ry=y; t_sdx=t_sdy=0.f; } return; }
      if(!t_cam && dx*dx+dy*dy>HUB_DEAD*HUB_DEAD && ring_clean_seq()){ t_cam=3; t_rx=t_x0; t_ry=t_y0; tm_log2("ring turn",0,0); }
      if(t_cam==3){ ring_rotate((x-t_rx)*RING_GAIN,(t_ry-y)*RING_GAIN); t_rx=x; t_ry=y; return; }
      if(t_cam==2){ hub_drag(x,y); return; } }
    // Sommie Dress Up (MascotCustomizeMenu, MascotAccChangeMenu: "R Control Camera"): a drag that starts off the list drives the
    // right stick like the colour screen (t_cam 4)
    if(g_menu && !t_swiped){ float dx=x-t_x0, dy=y-t_y0;
      if(!t_cam && dx*dx+dy*dy>HUB_DEAD*HUB_DEAD && (str_eq(il_cname(g_menu),"MascotCustomizeMenu") || str_eq(il_cname(g_menu),"MascotAccChangeMenu")
         || str_eq(il_cname(g_menu),"AccessoryShopBuyMenu") || str_eq(il_cname(g_menu),"AccessoryShopChangeMenu"))){   // + boutique Buy / Change (R turns the camera)
        float bx0,by0,bx1,by1; if(!menu_bounds(g_menu,&bx0,&by0,&bx1,&by1) || t_x0<bx0-10.f || t_x0>=bx1+10.f || t_y0<by0-10.f || t_y0>=by1+10.f){
          t_cam=4; t_rx=x; t_ry=y; t_sdx=t_sdy=0.f; tm_log2("stick camera (menu)",0,0); } }
      if(t_cam==4){ t_sdx+=x-t_rx; t_sdy+=y-t_ry; t_rx=x; t_ry=y; return; }
      // world map free camera (Gmap...GmapFreeCameraSequence: TryLRMove / TryUDMove read the LEFT stick): the map follows the finger
      if(!t_cam && dx*dx+dy*dy>HUB_DEAD*HUB_DEAD){ u64 fc=proc_find("GmapFreeCameraSequence");
        if(fc && !proc_sus(fc)){ t_cam=5; t_rx=x; t_ry=y; t_sdx=t_sdy=0.f; tm_log2("world map camera",0,0); } }
      if(t_cam==5){ t_sdx+=x-t_rx; t_sdy+=y-t_ry; t_rx=x; t_ry=y; return; } }
    // in a menu, a drag scrolls: one d-pad step per SWIPE_Y (rows) / SWIPE_X (columns) of travel, in the finger's direction
    // (drag down = cursor down, drag right = right; the user found the content-follows-finger direction inverted)
    // the steps stop at the first / last row instead of wrapping around (t_pred: the row the queued steps will reach)
    // the talk log (App.Talk3D.TalkLogSequence: d-pad Up / Down move its cursor through the lines): a vertical drag steps it
    // the way a drag steps a menu (finger down = cursor down)
    if(!g_menu){ u64 tl=proc_find("TalkLogSequence"); if(tl && !proc_sus(tl)){ float dy=y-t_sy;
        if(dy>=SWIPE_Y){ q_push(BTN_D,1,1); t_sy+=SWIPE_Y; if(!t_swiped) tm_log2("talk log scroll",0,0); t_swiped=1; }
        else if(dy<=-SWIPE_Y){ q_push(BTN_U,1,1); t_sy-=SWIPE_Y; if(!t_swiped) tm_log2("talk log scroll",0,0); t_swiped=1; } } }
    if(g_menu){ float dx=x-t_sx, dy=y-t_sy; if(!t_swiped) t_pred=RDS32(g_menu+0xa0); int n=menu_items(g_menu);
      if(dy>=SWIPE_Y){ if(t_pred<n-1){ q_push(BTN_D,1,1); t_pred++; } t_sy+=SWIPE_Y; t_swiped=1; }         // finger down: next rows
      else if(dy<=-SWIPE_Y){ if(t_pred>0){ q_push(BTN_U,1,1); t_pred--; } t_sy-=SWIPE_Y; t_swiped=1; }
      else if(dx>=SWIPE_X){ q_push(BTN_R,1,1); t_sx+=SWIPE_X; t_swiped=1; }
      else if(dx<=-SWIPE_X){ q_push(BTN_L,1,1); t_sx-=SWIPE_X; t_swiped=1; } }
  } else if(t_down) touch_release();
}
static void touch_release(void){
    t_down=0; g_hold=0;
    if(t_held && t_hold_off){ t_cam=0; g_cam_rs_x=g_cam_rs_y=0; return; }   // the hold outlived its screen: not a tap
    if(t_cam==8){ u64 sp=stamp_proc(); int md= sp ? RDS32(sp+0xc8) : -1;
      if(md==0 || md==1){ stamp_goto(sp,t_x,t_y); press(BTN_A); } tm_log2("stamp drag: lift, mode",md,0); }
    if(t_cam==9){ feh_drag_end(t_x,t_y); t_cam=0; return; }   // Somniel: a unit drag ends where the finger lifts
    if(t_cam){ if(t_cam==6) g_ls_x=g_ls_y=0; t_cam=0; g_cam_rs_x=g_cam_rs_y=0; return; }   // a camera drag is not a tap
    float dx=t_x-t_x0, dy=t_y-t_y0;
    if(!t_swiped && dx*dx+dy*dy<30.f*30.f){ int held= q_phase==1 && q_cur; q_clear(); if(held) q_push(0,1,1); on_tap(t_x,t_y); }
}
