package com.cndrih.oreshnik.device
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class DeviceUseAccessibilityService:AccessibilityService(){
 override fun onServiceConnected(){super.onServiceConnected();current=this}
 override fun onAccessibilityEvent(event:AccessibilityEvent?)=Unit
 override fun onInterrupt()=Unit
 override fun onDestroy(){if(current===this)current=null;super.onDestroy()}
 fun executeAction(a:Map<String,String>):String {
  return when(a["action"]?.lowercase()){
   "back"->if(performGlobalAction(GLOBAL_ACTION_BACK))"Back pressed" else "Back unavailable"
   "tap"->{val x=a["x"]?.toFloatOrNull()?:return "x and y required";val y=a["y"]?.toFloatOrNull()?:return "x and y required";val p=Path().apply{moveTo(x,y)};val g=GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(p,0,90)).build();if(dispatchGesture(g,null,null))"Tap dispatched" else "Tap rejected"}
   "swipe"->{val x=a["x1"]?.toFloatOrNull()?:return "x1,y1,x2,y2 required";val y=a["y1"]?.toFloatOrNull()?:return "x1,y1,x2,y2 required";val x2=a["x2"]?.toFloatOrNull()?:return "x1,y1,x2,y2 required";val y2=a["y2"]?.toFloatOrNull()?:return "x1,y1,x2,y2 required";val p=Path().apply{moveTo(x,y);lineTo(x2,y2)};val d=(a["duration_ms"]?.toLongOrNull()?:450L).coerceIn(80,1800);val g=GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(p,0,d)).build();if(dispatchGesture(g,null,null))"Swipe dispatched" else "Swipe rejected"}
   "type_text"->{val root=rootInActiveWindow?:return "No active window";val node=root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?:return "No focused input";val b=Bundle().apply{putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,a["text"].orEmpty().take(2000))};if(node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,b))"Text entered" else "Input rejected text"}
   "scroll"->{val root=rootInActiveWindow?:return "No active window";val node=findScroll(root)?:return "No scrollable element";val action=if(a["direction"]=="up")AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD else AccessibilityNodeInfo.ACTION_SCROLL_FORWARD;if(node.performAction(action))"Scrolled" else "Scroll unavailable"}
   else->"Unsupported Device Use action"
  }
 }
 private fun findScroll(n:AccessibilityNodeInfo):AccessibilityNodeInfo?{if(n.isScrollable&&n.isEnabled)return n;for(i in 0 until n.childCount)n.getChild(i)?.let{findScroll(it)?.let{found->return found}};return null}
 companion object{@Volatile var current:DeviceUseAccessibilityService?=null;private set}
}
