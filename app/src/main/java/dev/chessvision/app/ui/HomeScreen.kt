package dev.chessvision.app.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.chessvision.app.R
import dev.chessvision.app.session.*
import java.time.*
import java.time.format.DateTimeFormatter
import java.util.Locale

internal val Ink=Color(0xff123b36)
private val Mint=Color(0xffa1f2cc)
private val Muted=Color(0xff586e68)
private val Paper=Color(0xfff4f6f2)
internal val ChessColors=lightColorScheme(
    primary=Color(0xff116653),onPrimary=Color.White,primaryContainer=Mint,onPrimaryContainer=Ink,
    secondary=Color(0xff38695d),secondaryContainer=Color(0xffdbefe5),onSecondaryContainer=Ink,
    background=Paper,onBackground=Ink,surface=Color.White,onSurface=Ink,onSurfaceVariant=Muted,
    surfaceVariant=Color(0xffe5ede6),surfaceContainer=Paper,surfaceContainerHigh=Color.White,
    surfaceContainerHighest=Color(0xffe7eee8),outlineVariant=Color(0xffdbe4dd),outline=Color(0xff719287))

internal enum class Page { HOME, LIBRARY, GAME, NEW }

@Composable
internal fun AppIcon(icon:String,tint:Color=Ink) {
    Canvas(Modifier.size(22.dp)) {
        val pen=Stroke(width=1.85f,cap=StrokeCap.Round,join=StrokeJoin.Round)
        fun line(x:Float,y:Float,u:Float,v:Float)=drawLine(tint,Offset(x,y),Offset(u,v),pen.width,StrokeCap.Round)
        scale(size.minDimension/24f,pivot=Offset.Zero) {
            when(icon) {
                "plus" -> { line(5f,12f,19f,12f);line(12f,5f,12f,19f) }
                "back" -> { line(3f,12f,20f,12f);line(3f,12f,10f,5f);line(3f,12f,10f,19f) }
                "next" -> { line(10f,7f,15f,12f);line(10f,17f,15f,12f) }
                "home" -> drawPath(Path().apply {
                    moveTo(3f,10f);lineTo(12f,3f);lineTo(21f,10f);lineTo(21f,21f)
                    lineTo(15f,21f);lineTo(15f,14f);lineTo(9f,14f);lineTo(9f,21f);lineTo(3f,21f);close()
                },tint,style=pen)
                "games" -> for(i in 0..3) drawRoundRect(tint,Offset(3f+i%2*10.5f,3f+i/2*10.5f),
                    Size(7.5f,7.5f),CornerRadius(1.8f),style=pen)
                "storage" -> {
                    for(y in listOf(3.5f,13.5f)) {
                        drawRoundRect(tint,Offset(2.5f,y),Size(19f,7f),CornerRadius(2f),style=pen)
                        drawCircle(tint,1.25f,Offset(6.5f,y+3.5f))
                    }
                }
            }
        }
    }
}

@Composable
internal fun GameBar(title:String,onBack:()->Unit,onNew:(()->Unit)?=null) {
    Row(Modifier.fillMaxWidth().padding(end=12.dp).heightIn(min=60.dp),verticalAlignment=Alignment.CenterVertically) {
        IconButton(onClick=onBack) { Box(Modifier.semantics { contentDescription="Назад" }) { AppIcon("back") } }
        Text(title,Modifier.weight(1f),fontWeight=FontWeight.Bold,fontSize=19.sp)
        if(onNew!=null) FilledTonalButton(onClick=onNew,contentPadding=PaddingValues(horizontal=12.dp)) {
            AppIcon("plus");Text("Новая партия")
        }
    }
}

@Composable
private fun RecordPanel(enabled:Boolean,onNew:()->Unit) {
    Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(26.dp))
        .background(Brush.linearGradient(listOf(Color(0xff103c36),Color(0xff176152))))) {
        Canvas(Modifier.matchParentSize()) {
            val step=size.width/9
            rotate(-14f) {
                for(i in 3..11) for(j in -2..(size.height/step).toInt()+3)
                    if((i+j)%2==0) drawRect(Mint.copy(alpha=.016f*(i-2)),Offset(i*step,j*step),Size(step,step))
            }
        }
        Image(painterResource(R.drawable.knight_portrait),null,Modifier.align(Alignment.BottomEnd)
            .fillMaxWidth(.41f).offset(x=4.dp,y=8.dp).aspectRatio(140/174f))
        Column(Modifier.padding(20.dp)) {
            Text("Запись партии",Modifier.fillMaxWidth(.72f),color=Color.White,fontSize=23.sp,fontWeight=FontWeight.Bold)
            Spacer(Modifier.height(6.dp))
            Text("Видео и протокол\nс реальной доски",Modifier.fillMaxWidth(.68f),color=Color(0xffc5e3d8),fontSize=15.sp,lineHeight=21.sp)
            Spacer(Modifier.height(22.dp))
            Button(onClick=onNew,enabled=enabled,modifier=Modifier.heightIn(min=50.dp),
                colors=ButtonDefaults.buttonColors(containerColor=Mint,contentColor=Ink),
                contentPadding=PaddingValues(horizontal=15.dp)) {
                AppIcon("plus");Spacer(Modifier.width(5.dp))
                Text("Новая партия",fontSize=16.sp,fontWeight=FontWeight.Bold)
            }
        }
    }
}

internal fun gameDate(ms:Long):String {
    val date=Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault())
    val today=LocalDate.now()
    val day=when(date.toLocalDate()) {
        today -> "Сегодня"
        today.minusDays(1) -> "Вчера"
        else -> date.format(DateTimeFormatter.ofPattern(if(date.year==today.year) "d MMMM" else "d MMM yyyy",Locale.forLanguageTag("ru")))
    }
    return "$day, "+date.format(DateTimeFormatter.ofPattern("HH:mm"))
}

@Composable
private fun GameRow(game:SavedGame,onOpen:()->Unit) {
    val board=remember(game.startFen,game.moves) {
        squaresFromFen(runCatching { game.snapshot().fen }.getOrDefault(game.startFen))
    }
    val video=game.videos.any { it.status in setOf(VideoStatus.READY,VideoStatus.INTERRUPTED) }
    val result=game.resultLabel()
    Surface(onClick=onOpen,shape=RoundedCornerShape(18.dp),color=Color.White,
        border=BorderStroke(1.dp,Color(0xffe4eae3))) {
        Row(Modifier.fillMaxWidth().padding(12.dp),verticalAlignment=Alignment.CenterVertically,
            horizontalArrangement=Arrangement.spacedBy(12.dp)) {
            Box(Modifier.size(60.dp)) { BoardGrid(board,compact=true) }
            Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(5.dp)) {
                Text(gameDate(game.createdAtMs),fontWeight=FontWeight.SemiBold,fontSize=16.sp)
                Text(result+if(video) "  ·  Видео" else "",color=Muted,style=MaterialTheme.typography.bodyMedium)
            }
            AppIcon("next",Muted)
        }
    }
}

@Composable
internal fun Library(page:Page,sessions:SessionState,analyzing:Boolean,stateGames:LazyListState,onPage:(Page)->Unit,
    onStorage:()->Unit,onOpen:(String)->Unit) {
    val home=page==Page.HOME
    val games=remember(sessions.games) { sessions.games.sortedByDescending { it.createdAtMs } }
    val recent=remember(games) { games.filterNot { it.emptyDraft() }.take(3) }
    val stateHome=androidx.compose.foundation.lazy.rememberLazyListState()
    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
        Row(Modifier.fillMaxWidth().padding(horizontal=18.dp).heightIn(min=76.dp),
            verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
            if(home) {
                Image(painterResource(R.drawable.ic_chessvision),null,Modifier.size(40.dp)
                    .background(Ink,RoundedCornerShape(13.dp)))
                Text("ChessVision",fontSize=24.sp,letterSpacing=(-.8).sp,fontWeight=FontWeight.Bold)
            } else {
                Text("Партии",Modifier.weight(1f),fontSize=24.sp,fontWeight=FontWeight.Bold)
                Button(onClick={onPage(Page.NEW)},enabled=sessions.loaded) {
                    AppIcon("plus",Color.White);Text("Новая партия")
                }
            }
        }
        LazyColumn(Modifier.weight(1f),state=if(home) stateHome else stateGames,
            contentPadding=PaddingValues(start=16.dp,end=16.dp,bottom=18.dp),
            verticalArrangement=Arrangement.spacedBy(10.dp)) {
            if(home) item { RecordPanel(sessions.loaded) { onPage(Page.NEW) } }
            if(!sessions.loaded) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            sessions.error?.let { item { Text(it,color=MaterialTheme.colorScheme.error) } }
            if(analyzing && sessions.current!=null) item {
                Surface(onClick={onOpen(sessions.current.id)},color=Color(0xffdeeee4),shape=RoundedCornerShape(16.dp)) {
                    Column(Modifier.fillMaxWidth().padding(14.dp)) {
                        Text("Идёт разбор  ·  "+gameDate(sessions.current.createdAtMs),fontWeight=FontWeight.Bold)
                        Text("Посмотреть ход анализа →",color=MaterialTheme.colorScheme.primary)
                    }
                }
            }
            if((games.isEmpty() || home && recent.isEmpty()) && sessions.loaded) item {
                Text("Здесь появятся записи ваших партий",Modifier.padding(vertical=24.dp),color=Muted)
            } else if(home && games.isNotEmpty()) item {
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                    Text("Недавние партии",Modifier.weight(1f),fontWeight=FontWeight.Bold,fontSize=19.sp)
                    TextButton(onClick={onPage(Page.LIBRARY)}) { Text("Все (${games.size}) →") }
                }
            }
            items(if(home) recent else games,key={it.id}) { game -> GameRow(game) { onOpen(game.id) } }
        }
        Surface(shadowElevation=4.dp) {
            Row(Modifier.fillMaxWidth().padding(vertical=7.dp)) {
                listOf("home" to "Главная","games" to "Партии","storage" to "Хранилище").forEachIndexed { i,(icon,label) ->
                    val selected=i==if(home) 0 else 1
                    Column(Modifier.weight(1f).clickable {
                        when(i) { 0->onPage(Page.HOME);1->onPage(Page.LIBRARY);else->onStorage() }
                    }.padding(vertical=3.dp),horizontalAlignment=Alignment.CenterHorizontally) {
                        Box(Modifier.background(if(selected) Color(0xffd5f4e5) else Color.Transparent,RoundedCornerShape(20.dp))
                            .padding(horizontal=17.dp,vertical=5.dp)) { AppIcon(icon,if(selected) Ink else Muted) }
                        Text(label,fontWeight=if(selected) FontWeight.Bold else FontWeight.Normal,fontSize=12.sp,
                            color=if(selected) Ink else Muted)
                    }
                }
            }
        }
    }
}
