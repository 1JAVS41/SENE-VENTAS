package com.sene.ventas
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.content.ContentValues
import org.json.JSONArray
import org.json.JSONObject
private class HistoryDb(context:Context):SQLiteOpenHelper(context,"sene_history.db",null,1){
 override fun onCreate(db:SQLiteDatabase){db.execSQL("CREATE TABLE sales (id INTEGER PRIMARY KEY AUTOINCREMENT, data TEXT NOT NULL)");db.execSQL("CREATE TABLE moves (id INTEGER PRIMARY KEY AUTOINCREMENT, data TEXT NOT NULL)")}
 override fun onUpgrade(db:SQLiteDatabase,oldVersion:Int,newVersion:Int){}
 fun migrate(context:Context){
  val prefs=context.getSharedPreferences("sene_ventas_local",0)
  if(prefs.getBoolean("history_migrated_v1",false))return
  val raw=prefs.getString("datos",null)
  val legacy=try{if(raw.isNullOrBlank())JSONObject() else JSONObject(raw)}catch(_:Exception){JSONObject()}
  val db=writableDatabase
  db.beginTransaction()
  try{
   val sales=legacy.optJSONArray("sales")?:JSONArray()
   for(i in 0 until sales.length()){val x=sales.optJSONObject(i)?:continue;db.insert("sales",null,ContentValues().apply{put("data",x.toString())})}
   val moves=legacy.optJSONArray("moves")?:JSONArray()
   for(i in 0 until moves.length()){val x=moves.optJSONObject(i)?:continue;db.insert("moves",null,ContentValues().apply{put("data",x.toString())})}
   db.setTransactionSuccessful()
  }finally{db.endTransaction()}
  legacy.remove("sales");legacy.remove("moves")
  prefs.edit().putString("datos",legacy.toString()).putBoolean("history_migrated_v1",true).apply()
 }
 fun all(table:String):JSONArray{val result=JSONArray();readableDatabase.rawQuery("SELECT data FROM $table ORDER BY id ASC",null).use{c->while(c.moveToNext())try{result.put(JSONObject(c.getString(0)))}catch(_:Exception){}};return result}
 fun replace(table:String,array:JSONArray):Boolean{val db=writableDatabase;db.beginTransaction();try{db.delete(table,null,null);for(i in 0 until array.length()){val x=array.optJSONObject(i)?:continue;if(db.insert(table,null,ContentValues().apply{put("data",x.toString())})<0)return false};db.setTransactionSuccessful();return true}finally{db.endTransaction()}}
 fun append(table:String,item:JSONObject):Boolean=writableDatabase.insert(table,null,ContentValues().apply{put("data",item.toString())})>=0
 fun appendMany(table:String,items:List<JSONObject>):Boolean{val db=writableDatabase;db.beginTransaction();try{for(item in items)if(db.insert(table,null,ContentValues().apply{put("data",item.toString())})<0)return false;db.setTransactionSuccessful();return true}finally{db.endTransaction()}}
}
object Store {
 private const val PREF="sene_ventas_local"; private const val KEY="datos"
 @Volatile private var history:HistoryDb?=null
 @Synchronized private fun db(c:Context):HistoryDb {val h=history?:HistoryDb(c.applicationContext).also{history=it};h.migrate(c.applicationContext);return h}
 private fun root(c:Context):JSONObject { val raw=c.getSharedPreferences(PREF,0).getString(KEY,null); return try { if(raw==null) JSONObject() else JSONObject(raw) } catch(e:Exception){ JSONObject() } }
 // M4 (auditoría 2026-12-27): commit (no apply) para saber si de
 // verdad quedó guardado antes de seguir con el siguiente paso.
 private fun put(c:Context,r:JSONObject):Boolean{ val ok=c.getSharedPreferences(PREF,0).edit().putString(KEY,r.toString()).commit(); if(ok)try{ReportFile.update(c,r)}catch(_:Exception){}; return ok }
 fun products(c:Context)=root(c).optJSONArray("products")?:JSONArray()
 fun masterProducts(c:Context):JSONArray{val prefs=c.getSharedPreferences(PREF,0);val saved=prefs.getString("master_products",null);if(!saved.isNullOrBlank())return try{JSONArray(saved)}catch(_:Exception){JSONArray()};val current=products(c);if(shift(c)==null)prefs.edit().putString("master_products",current.toString()).apply();return current}
 fun sales(c:Context)=db(c).all("sales")
 fun moves(c:Context)=db(c).all("moves")
 fun shift(c:Context)=root(c).optJSONObject("shift")
 fun phone(c:Context)=root(c).optString("phone","")
 fun setPhone(c:Context,p:String):Boolean{ val r=root(c);r.put("phone",p);return put(c,r) }
 // La foto del producto es solo su referencia en "photo" (el JPEG vive
 // en un archivo interno, ver ProductPhoto.kt); se verifica al guardar
 // igual que código, stock y precio. Sin foto, "photo" no existe.
 fun saveProducts(c:Context,a:JSONArray,saveAsMaster:Boolean=true):Boolean{val r=root(c);r.put("products",a).put("stockUpdatedAt",System.currentTimeMillis());if(saveAsMaster&&shift(c)==null)c.getSharedPreferences(PREF,0).edit().putString("master_products",a.toString()).commit();if(!put(c,r))return false;val back=products(c);if(back.length()!=a.length())return false;for(i in 0 until a.length()){val want=a.optJSONObject(i)?:continue;val got=back.optJSONObject(i)?:return false;if(got.optString("code")!=want.optString("code")||got.optInt("stock")!=want.optInt("stock")||moneyToCents(got.optDouble("price"))!=moneyToCents(want.optDouble("price"))||got.optString("photo")!=want.optString("photo"))return false};return true}
 fun publishMasterProducts(c:Context,a:JSONArray):Boolean=c.getSharedPreferences(PREF,0).edit().putString("master_products",a.toString()).commit()
 fun stockUpdatedAtText(c:Context):String{val ts=root(c).optLong("stockUpdatedAt",0L);return if(ts>0L)java.text.SimpleDateFormat("dd/MM/yyyy HH:mm:ss",java.util.Locale("es","MX")).format(java.util.Date(ts)) else "Sin registro previo de actualización"}
 fun saveSales(c:Context,a:JSONArray):Boolean{val ok=db(c).replace("sales",a);if(ok)try{ReportFile.update(c)}catch(_:Exception){};return ok}
 fun saveShift(c:Context,s:JSONObject?):Boolean{val r=root(c);if(s==null)r.remove("shift")else r.put("shift",s);return put(c,r)}
 fun addSale(c:Context,x:JSONObject):Boolean=addSales(c,listOf(x))
 fun addSales(c:Context,items:List<JSONObject>):Boolean{if(items.isEmpty())return true;val employeeId=shift(c)?.optString("employeeId").orEmpty();items.forEach{if(it.optString("employeeId").isBlank()&&employeeId.isNotBlank())it.put("employeeId",employeeId)};val ok=db(c).appendMany("sales",items);if(ok)try{ReportFile.update(c)}catch(_:Exception){};return ok}
 fun addMove(c:Context,x:JSONObject):Boolean{val employeeId=shift(c)?.optString("employeeId").orEmpty();if(x.optString("employeeId").isBlank()&&employeeId.isNotBlank())x.put("employeeId",employeeId);val ok=db(c).append("moves",x);if(ok)try{ReportFile.update(c)}catch(_:Exception){};return ok}
 // ---- Diario de venta (M4, auditoría 2026-12-27) ----
 // Venta, stock y cola viven en almacenes distintos y no hay una sola
 // transacción que los abarque. Antes de tocar nada se anota aquí, con
 // commit, TODO lo que la venta va a hacer (renglones, stock antes y
 // después por código y la línea [EC] ya construida). Si el teléfono
 // muere entre pasos, al volver se completa lo que falte sin duplicar
 // (recoverSaleJournal) y el diario se borra solo cuando todo quedó.
 private const val JOURNAL_PREF="sene_sale_journal"
 @Synchronized fun writeSaleJournal(c:Context,journal:JSONObject):Boolean=
  c.getSharedPreferences(JOURNAL_PREF,0).edit().putString("journal",journal.toString()).commit()
 @Synchronized fun readSaleJournal(c:Context):JSONObject?{
  val raw=c.getSharedPreferences(JOURNAL_PREF,0).getString("journal",null)?:return null
  return try{JSONObject(raw)}catch(_:Exception){null}
 }
 @Synchronized fun clearSaleJournal(c:Context):Boolean=
  c.getSharedPreferences(JOURNAL_PREF,0).edit().remove("journal").commit()
 /**
  * Completa una venta que quedó a medias (M4). Idempotente: los
  * renglones que ya están no se repiten, el stock solo se ajusta si
  * sigue en el valor de antes (si ya cambió por otra operación no se
  * pisa) y el evento se encola una sola vez por su ID. Devuelve true
  * si no había diario o si todo quedó completado y el diario se borró.
  */
 @Synchronized fun recoverSaleJournal(c:Context):Boolean{
  val journal=readSaleJournal(c)?:return true
  try{
   val items=journal.optJSONArray("items")?:JSONArray()
   val existing=sales(c)
   fun rowCount(ticketId:String,type:String,code:String):Int{
    var n=0;for(i in 0 until existing.length()){val x=existing.optJSONObject(i)?:continue
     if(x.optString("ticketId")==ticketId&&x.optString("type","SALE")==type&&x.optString("code")==code)n++}
    return n
   }
   val missing=ArrayList<JSONObject>();val wanted=HashMap<String,Int>()
   for(i in 0 until items.length()){
    val item=items.optJSONObject(i)?:continue
    val key=item.optString("ticketId")+"|"+item.optString("type","SALE")+"|"+item.optString("code")
    val already=rowCount(item.optString("ticketId"),item.optString("type","SALE"),item.optString("code"))
    val seen=wanted[key]?:0;wanted[key]=seen+1
    if(seen>=already)missing.add(item)
   }
   if(missing.isNotEmpty()&&!addSales(c,missing))return false
   val before=journal.optJSONObject("stockBefore")?:JSONObject()
   val after=journal.optJSONObject("stockAfter")?:JSONObject()
   if(after.length()>0){
    val products=products(c);var changed=false
    val keys=after.keys()
    while(keys.hasNext()){
     val code=keys.next()
     for(i in 0 until products.length()){
      val p=products.optJSONObject(i)?:continue
      if(p.optString("code")==code){
       if(p.optInt("stock")==before.optInt(code,Int.MIN_VALUE)&&p.optInt("stock")!=after.optInt(code)){
        p.put("stock",after.optInt(code));changed=true
       }
       break
      }
     }
    }
    if(changed&&!saveProducts(c,products))return false
   }
   val events=journal.optJSONArray("events")?:JSONArray()
   for(i in 0 until events.length()){
    val line=events.optString(i)
    if(line.isNotBlank()&&!SeneSync.enqueue(c,line))return false
   }
   return clearSaleJournal(c)
  }catch(_:Exception){return false}
 }
 // F-11: pesos a centavos REDONDEANDO, no recortando: 19.99*100 en Double
 // es 1998.9999... y recortar daría 1998 (se perdería 1 centavo).
 fun moneyToCents(value:Double):Long=kotlin.math.round(value*100.0).toLong()
 private fun providerExpensesCents(c:Context,since:Long=0L,employeeId:String?=null):Long{val all=moves(c);var total=0L;for(i in 0 until all.length()){val x=all.optJSONObject(i)?:continue;if(x.optString("type")=="PROVIDER_PAYMENT"&&x.optLong("ts",0L)>=since&&(employeeId.isNullOrBlank()||x.optString("employeeId")==employeeId||x.optString("employeeId").isBlank()))total+=moneyToCents(x.optDouble("amount",0.0))};return total}
 fun providerExpenses(c:Context,since:Long=0L,employeeId:String?=null):Double=providerExpensesCents(c,since,employeeId)/100.0
 // F-21: préstamos entregados en el turno, en centavos enteros, para que el
 // consejero pueda mostrar el renglón sin volver a calcular la caja a mano.
 // Filtra por trabajador igual que los gastos a proveedor: un movimiento
 // viejo sin trabajador cuenta para todos, como antes.
 private fun loanDisbursementsCents(c:Context,since:Long=0L,employeeId:String?=null):Long{val movements=moves(c);var total=0L;for(i in 0 until movements.length()){val x=movements.optJSONObject(i)?:continue;if(x.optString("type")=="LOAN_DISBURSEMENT"&&x.optLong("ts",0L)>=since&&(employeeId.isNullOrBlank()||x.optString("employeeId")==employeeId||x.optString("employeeId").isBlank()))total+=moneyToCents(x.optDouble("amount",0.0))};return total}
 fun loanDisbursements(c:Context,since:Long=0L,employeeId:String?=null):Double=loanDisbursementsCents(c,since,employeeId)/100.0
 // F-11: la caja se suma en centavos enteros (apertura + ventas - proveedor
 // - préstamos) para que el ESP del cierre no pierda ni un centavo.
 // F-21: esta es LA fórmula de la caja esperada; el consejero y las
 // pantallas la usan, nadie la vuelve a calcular a mano.
 fun cashBalance(c:Context):Double{val s=shift(c)?:return 0.0;val start=s.optLong("startTs",0L);val all=sales(c);var soldCents=0L;for(i in 0 until all.length()){val x=all.optJSONObject(i)?:continue;if(x.optLong("ts",0L)>=start)soldCents+=moneyToCents(x.optDouble("subtotal",0.0))};return (moneyToCents(s.optDouble("cash",0.0))+soldCents-providerExpensesCents(c,start)-loanDisbursementsCents(c,start))/100.0}
 // F-34: el texto del precio se forma desde centavos enteros (parte entera
 // y resto con / y %), sin pasar por Double: 19.99 ya no depende de que
 // 1999/100.0 sea exacto en binario. El formato visible no cambia: $ con
 // 2 decimales, SIN separador de miles ("$1000.50"), como en toda la app.
 // El negativo sale igual que antes: "$-5.00", no "-$5.00".
 fun moneyCents(cents:Long):String{val neg=cents<0;val a=if(neg)-cents else cents;return "$"+(if(neg)"-" else "")+(a/100)+"."+String.format(java.util.Locale.US,"%02d",a%100)}
 fun money(v:Double)=moneyCents(moneyToCents(v))
}